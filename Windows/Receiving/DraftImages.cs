using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text.Json.Serialization;

namespace InputLink;

// Slow UIA reads run off the editing thread. Only an explicit, verified image
// command can temporarily take ownership of the receiver's foreground editor.
internal sealed class DraftImages(CancellationToken stop, Func<object, bool> send, FileTarget files)
{
    internal const int ByteLimit = 512 * 1024;
    internal sealed record Tile(int Position, byte[] Data, string Key, bool Remove, bool Preview, string? Pixels = null)
    {
        internal long Seen { get; } = Environment.TickCount64;
        internal string? RenderId { get; init; }
        internal string ChildKey { get; init; } = "";
        internal bool Recent => Environment.TickCount64 - Seen < 2400;
        public string Fingerprint { get; } = Key + "/" + Convert.ToHexString(SHA256.HashData(Data)) +
            (Pixels == null ? "" : "/" + Pixels);
        public string Id(string ticket) => Convert.ToHexStringLower(SHA256.HashData(
            Encoding.UTF8.GetBytes($"{ticket}/{Position}/{Fingerprint}")))[..32];
        public override string ToString() => nameof(Tile);
    }
    internal sealed record Stamp(string Lease, string Ticket, string Epoch, int Revision, string PinnedScope)
    {
        internal bool Matches(Stamp next) => this == next || PinnedScope.Length > 0 &&
            Lease == next.Lease && Ticket == next.Ticket && PinnedScope == next.PinnedScope;
    }

    internal sealed class Alignment(string? expected)
    {
        internal string? Expected { get; } = expected;
        internal string? Found { get; set; }
        internal bool Exact => Expected != null && Expected == Found;
        internal bool Sample { get; init; }
        internal Raster? Capture { get; set; }
    }

    // Cache-only comparison. The reference stays fixed; never replace it
    // with a near match, or gradual changes could drift into another image.
    // The one-pixel margin is wholly inside the original approved button.
    internal sealed class Raster(int width, int height, byte[] rgb)
    {
        private int Width => width;
        private int Height => height;
        private byte[] Bytes => rgb;
        internal void Clear() => Array.Clear(rgb);

        internal bool Repaint(Raster other)
        {
            if (other.Width != width || other.Height != height || width < 12 || height < 12) return false;
            int w = width - 2, h = height - 2, border = Math.Min(12, Math.Min(w, h) / 8);
            int core = (w - 2 * border) * (h - 2 * border) * 3;
            int coreLimit = core / 2000, edgeLimit = (w * h * 3 - core) * 35 / 10000;
            bool Near(int dx, int dy)
            {
                int inner = 0, edge = 0;
                for (int y = 0; y < h; y++)
                {
                    int row = ((y + 1) * width + 1) * 3, shifted = row + (dy * width + dx) * 3;
                    for (int c = 0; c < w * 3; c++)
                    {
                        int delta = Math.Abs(rgb[row + c] - other.Bytes[shifted + c]);
                        if (delta == 0) continue;
                        if (y < border || y >= h - border || c < border * 3 || c >= (w - border) * 3)
                        {
                            if (delta > 20 || ++edge > edgeLimit) return false;
                        }
                        else if (delta > 2 || ++inner > coreLimit) return false;
                    }
                }
                return true;
            }
            if (Near(0, 0)) return true;
            int matches = 0;
            for (int y = -1; y <= 1; y++)
            for (int x = -1; x <= 1; x++)
                if ((x != 0 || y != 0) && Near(x, y) && ++matches > 1) return false;
            return matches == 1;
        }
    }

    // Only per-ready opaque labels, digests and bounded in-memory RGB
    // thumbnails survive ordinary focus changes. No editor keys, draft text
    // or full-size images. Take still requires the live ticket and imageId.
    internal sealed class PinnedCache
    {
        private readonly string prefix = Fields.Token();
        // Only the single capture worker touches these exact digests.
        private readonly Dictionary<string, string> samples = [];
        // At most two fixed RGB thumbnails per verified image, eight
        // buttons' worth. No full-size detail, local IDs or text.
        private sealed record ReferenceImage(string Slot, string Source, string Id, Raster Sample);
        private readonly List<ReferenceImage> renders = [];
        private PinnedCache() { }

        internal static PinnedCache? Negotiate(JsonElement message, bool pinned, bool actions) =>
            pinned && actions && message.Str("type") == "ready" && message.Str("lease").Ticket() &&
            message.Flag("pinnedCache") ? new() : null;

        internal string Composer(string key)
        {
            // FocusEditor.Find includes the focused child HWND and its class
            // in the action key. Chromium can change both when focus returns
            // by mouse instead of UIA. For cache matching alone, keep the
            // process, top-level HWND and full editor runtime ID. Treat any
            // unfamiliar key as opaque rather than guessing its structure.
            string editor = key.Split('/') is [var pid, var window, _, _, var runtime, "chat"] &&
                pid.Length > 0 && window.Length > 0 && runtime.Length > 0
                ? $"uia/{pid}/{window}/{runtime}" : $"exact/{key}";
            return Convert.ToHexStringLower(SHA256.HashData(
                Encoding.UTF8.GetBytes($"{prefix}/composer/{editor}")))[..32];
        }

        internal string Detail(string composer, Tile tile) => tile.Id($"{prefix}/detail/{composer}");

        // A slot only says the button is present. It never identifies its
        // pixels or grants permission to open, remove or restore a detail.
        internal string Slot(string composer, string key) => Convert.ToHexStringLower(SHA256.HashData(
            Encoding.UTF8.GetBytes($"{prefix}/slot/{composer}/{key}")))[..32];

        internal Alignment Reference(string composer, string key, string child = "") =>
            new(samples.GetValueOrDefault(Slot(Slot(composer, key), child))) { Sample = true };

        internal void ClearRenders()
        {
            lock (renders)
            {
                foreach (var item in renders) item.Sample.Clear();
                renders.Clear();
            }
        }

        internal string? Render(string composer, string key, string child, Raster? sample, Func<bool> live,
            bool remember = true)
        {
            if (sample == null || child.Length == 0) return null;
            string slot = Slot(composer, key);
            string source = Slot(slot, child);
            lock (renders)
            {
                if (!live()) return null;
                var prior = renders.Where(r => r.Slot == slot).ToArray();
                var matches = prior.Where(r => r.Source == source && r.Sample.Repaint(sample)).ToArray();
                if (matches.Length > 0) return matches.Length == 1 ? matches[0].Id : null;
                // Keep the original even through a long hover animation.
                // A third unrelated rendering gets no approximate match.
                if (!remember || prior.Length == 2) return null;
                if (renders.Count == 16)
                {
                    renders[0].Sample.Clear();
                    renders.RemoveAt(0);
                }
                string id = Guid.NewGuid().ToString("N");
                renders.Add(new ReferenceImage(slot, source, id, sample));
                return id;
            }
        }

        internal void Remember(string key, Tile[] tiles)
        {
            string composer = Composer(key);
            foreach (var tile in tiles)
            {
                if (tile.Pixels == null) continue;
                string slot = Slot(Slot(composer, tile.Key), tile.ChildKey);
                if (!samples.ContainsKey(slot) && samples.Count >= 32) samples.Remove(samples.Keys.First());
                samples[slot] = tile.Pixels;
            }
        }
    }

    private sealed record Image(int pos, byte[] data, string imageId, bool canRemove, bool canPreview,
        string transfer, [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? detailId,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? slotId,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? renderId)
    {
        public override string ToString() => nameof(Image);
    }

    private sealed record Published(string Digest, Tile[] Tiles, bool Partial, Confirmation? Stability)
    {
        internal Published Interrupted() => Partial && Stability != null ? this with { Stability = null } : this;
    }

    // A watch lives only while its exact editor and foreground lease are valid.
    // Only negotiated pinned images survive text edits. The latest stamp is
    // still required for actions, with exact pixels checked before opening or removing.
    private sealed class Watch(Stamp stamp)
    {
        internal volatile Stamp Latest = stamp;
        internal volatile Published? Last;
        internal long Due;
        internal PendingChange? Pending;
    }

    private volatile Watch? active;
    private sealed record Paste(string Ticket, string Scope, string Key, string Transfer, long Deadline);
    private Paste? paste;
    private int running;

    [DllImport("user32.dll")] internal static extern nint SetThreadDpiAwarenessContext(nint context);

    internal static bool Eligible(TargetInfo? target, bool requested) =>
        requested && target is { Chat: true, Kind: "text", Snapshot: { } value } &&
        (!target.Mixed || value.Text.Contains('\uFFFC'));

    internal void Reset()
    {
        active = null;
        Interlocked.Exchange(ref paste, null);
    }

    internal void Pasted(string ticket, string scope, string key, string transfer) =>
        Interlocked.Exchange(ref paste, new Paste(ticket, scope, key, transfer, Environment.TickCount64 + 2000));

    internal void Observe(TargetInfo? target, bool requested, string lease, string id, string epoch, int revision,
        bool actions, string scope, MixedDraft draft, string pinnedScope = "", PinnedCache? cache = null)
    {
        if (!Eligible(target, requested) || stop.IsCancellationRequested)
        {
            Reset();
            if (target?.Kind is "password" or "pin") cache?.ClearRenders();
            return;
        }
        var next = new Stamp(lease, id, epoch, revision, target!.Mixed ? "" : pinnedScope);
        var watch = active;
        if (watch == null || !watch.Latest.Matches(next))
            active = watch = new Watch(next);
        else watch.Latest = next;
        if (Environment.TickCount64 < Volatile.Read(ref watch.Due) ||
            Interlocked.CompareExchange(ref running, 1, 0) != 0) return;
        var transfers = draft.Transfers();
        _ = Task.Run(() => Capture(target, watch, actions, scope, transfers, cache));
    }

    internal Tile? Take(JsonElement msg, string lease, string ticket, string epoch, int revision, bool remove)
    {
        if (msg.Str("lease") != lease || msg.Str("id") != ticket || msg.Str("epoch") != epoch ||
            msg.Num("revision") != revision || !Guid.TryParseExact(msg.Str("request"), "D", out _)) return null;
        var watch = active;
        if (watch?.Last is not { } last) return null;
        var current = watch.Latest;
        if (current.Lease != lease || current.Ticket != ticket || current.Epoch != epoch ||
            current.Revision != revision) return null;
        var result = last.Tiles.SingleOrDefault(t => t.Id(ticket) == msg.Str("imageId"));
        if (result == null || !(remove ? result.Position == -1 && result.Remove : result.Preview)) return null;
        // Stop an in-flight read before opening a modal. Keep previously
        // confirmed tiles until the first stable post-modal scan.
        var resumed = new Watch(current) { Last = last.Interrupted() };
        if (Interlocked.CompareExchange(ref active, resumed, watch) != watch) return null;
        return result;
    }

    // Missing or obscured pixels are not a deletion. Keep the last verified
    // inline preview while this exact draft remains current. An empty pinned
    // list from a successful, repeated read is an authoritative change.
    internal static Tile[] Merge(Tile[] previous, Tile[] fresh) =>
        fresh.Length == 0 || fresh[0].Position < 0 ? fresh :
        fresh.Concat(previous.Where(t => t.Position >= 0 && !fresh.Any(n => n.Position == t.Position)))
            .Take(8).OrderBy(t => t.Position).ToArray();

    internal static Tile? Retained(Tile[]? previous, string key, string child) =>
        child.Length == 0 ? null : previous?.FirstOrDefault(t => t.Key == key && t.ChildKey == child && t.Recent);

    // A viewer transition can temporarily hide an image, tint the same
    // button's pixels or make its preview pattern unavailable. Confirm these
    // changes on the next read before invalidating the phone's detail. New
    // buttons are published immediately. Every operation starts with an exact pixel check.
    internal sealed record PendingChange(string Signature, int Samples);
    internal static bool ConfirmLoss(Tile[]? previous, Tile[] fresh, ref PendingChange? pending,
        bool confirmInitialEmpty = false)
    {
        PendingChange? candidate = null;
        if (previous == null)
        {
            // A newly focused composer can still be rebuilding its strip.
            // An empty first frame would evict this editor's cached details.
            if (confirmInitialEmpty && fresh.Length == 0) candidate = new("", 0);
        }
        else if (fresh.Length < previous.Length && fresh.All(n => previous.Any(t => t.Key == n.Key)))
            candidate = new(string.Join('|', fresh.Select(t => t.Key)), 0);
        else if (fresh.Select(t => t.Key).SequenceEqual(previous.Select(t => t.Key)) &&
                 fresh.Where((t, i) => t.Fingerprint != previous[i].Fingerprint || !t.Preview && previous[i].Preview).Any())
        {
            // A sustained animation may never repeat an identical frame.
            // Publish its latest verified sample after four changing reads.
            candidate = new(string.Join('|', fresh.Select(t => $"{t.Fingerprint}:{t.Preview}")),
                (pending?.Samples ?? 0) + 1);
        }
        if (candidate is { Samples: < 4 } && pending?.Signature != candidate.Signature)
        {
            pending = candidate;
            return false;
        }
        pending = null;
        return true;
    }

    // Both UIA reads can omit the same button during a composer rebuild.
    // Show the verified subset immediately, but don't use it to evict any
    // hidden details until repeated complete scans confirm the same strip.
    // A long UIA stall between two samples does not count as observation.
    internal sealed record Confirmation(long Since, long Seen)
    {
        internal bool Settled => Seen - Since >= 1200;
    }

    internal static bool Provisional(Tile[]? previous, Tile[] fresh, bool incomplete, long now, ref Confirmation? state)
    {
        if (incomplete) { state = null; return true; }
        if (state == null || !state.Settled && now - state.Seen > 900 ||
            previous == null || previous.Length != fresh.Length ||
            fresh.Where((t, i) => t.Fingerprint != previous[i].Fingerprint ||
                t.ChildKey != previous[i].ChildKey || t.RenderId != previous[i].RenderId ||
                t.Preview != previous[i].Preview || t.Remove != previous[i].Remove).Any())
            state = new(now, now);
        else state = state with { Seen = now };
        return !state.Settled;
    }

    internal static object Frame(Stamp stamp, TargetInfo target, Tile[] tiles, bool actions, PinnedCache? cache,
        Func<Tile, string> transfer, out string hash, bool partial = false)
    {
        bool pinned = stamp.PinnedScope.Length != 0;
        string? composer = pinned && !target.Mixed && Eligible(target, actions) ? cache?.Composer(target.Key) : null;
        var images = tiles.Select(t => new Image(t.Position, t.Data, t.Id(stamp.Ticket),
            actions && t.Remove, actions && t.Preview, transfer(t),
            composer == null ? null : cache!.Detail(composer, t),
            composer == null ? null : cache!.Slot(composer, t.Key),
            composer == null ? null : t.RenderId)).ToArray();
        hash = string.Join(',', images.Select(i => $"{i.imageId}/{i.canRemove}/{i.canPreview}/{i.transfer}/{i.renderId}"));
        var frame = new Dictionary<string, object>
        {
            ["type"] = "draftImages", ["lease"] = stamp.Lease, ["id"] = stamp.Ticket,
            ["epoch"] = stamp.Epoch, ["revision"] = stamp.Revision, ["images"] = images
        };
        if (pinned)
        {
            frame["pinned"] = true;
            frame["pinnedScope"] = stamp.PinnedScope;
            if (composer != null)
            {
                frame["composerId"] = composer;
                if (partial)
                {
                    frame["pinnedPartial"] = true;
                    // A complete read of the same visible tiles must still
                    // be delivered so the phone can retire absent details.
                    hash = "partial/" + hash;
                }
            }
        }
        return frame;
    }

    private void Capture(TargetInfo target, Watch watch, bool actions, string scope, Dictionary<int, string> transfers,
        PinnedCache? cache)
    {
        bool Live() => !stop.IsCancellationRequested && active == watch;
        nint dpi = 0;
        long started = Environment.TickCount64;
        int interval = target.Mixed ? 690 : 0;
        bool published = false;
        var pending = watch.Pending;
        watch.Pending = null;
        try
        {
            if (!Live()) return;
            dpi = SetThreadDpiAwarenessContext(-4);
            if (dpi == 0) return;
            using var reader = new FocusEditor(stop);
            var last = watch.Last;
            bool pinned = watch.Latest.PinnedScope.Length > 0;
            bool caching = pinned && actions && cache != null;
            var tiles = reader.Previews(target, Live, caching ? null : last?.Tiles, pinned, caching ? cache : null);
            bool partial = caching && reader.PinnedPartial;
            if (partial && tiles == null) tiles = [];
            if (!Live() || tiles == null) return;
            var stability = last?.Stability;
            if (!target.Mixed)
            {
                // A single bad sample must not close an open preview, even
                // for peers that understand provisional strip updates.
                if (!ConfirmLoss(last?.Tiles, tiles, ref pending, confirmInitialEmpty: caching))
                {
                    watch.Pending = pending;
                    return;
                }
                if (caching)
                    partial = Provisional(last?.Tiles, tiles, partial, Environment.TickCount64, ref stability);
                interval = tiles.Length == 0 ? 280 : 360;
                if (partial && last?.Partial != true) interval = 0;
                else if (partial && stability != null) interval = 200;
            }
            else if (last != null)
            {
                var merged = Merge(last.Tiles, tiles);
                if (merged.Sum(t => t.Data.Length) <= ByteLimit) tiles = merged;
            }
            var stamp = watch.Latest;
            var offered = Volatile.Read(ref paste);
            if (offered != null && offered.Ticket == stamp.Ticket && offered.Scope == scope && Live() &&
                tiles.SingleOrDefault(t => t.Key == offered.Key) is { } added &&
                Environment.TickCount64 <= offered.Deadline &&
                Interlocked.CompareExchange(ref paste, null, offered) == offered)
                files.Remember(scope, added.Fingerprint, offered.Transfer);
            var used = new HashSet<string>();
            string Transfer(Tile t)
            {
                var transfer = "";
                if (tiles.Count(x => x.Fingerprint == t.Fingerprint) == 1)
                {
                    if (transfers.TryGetValue(t.Position, out var known)) files.Remember(scope, t.Fingerprint, known);
                    transfer = files.Recall(scope, t.Fingerprint);
                    if (!used.Add(transfer)) transfer = "";
                }
                return transfer;
            }
            var frame = Frame(stamp, target, tiles, actions, cache, Transfer, out var hash, partial);
            if (!Live()) return;
            if (last?.Digest == hash || Live() && send(frame))
            {
                watch.Last = new Published(hash, tiles, partial, stability);
                published = true;
                if (caching && Live()) cache!.Remember(target.Key, tiles);
            }
        }
        catch (Exception) { /* A temporary UIA or render failure is not an empty draft. */ }
        finally
        {
            // Missing geometry, an exception, a suppressed transient frame
            // and a failed send must all interrupt a pending deletion.
            if (!published && watch.Last is { Partial: true } last) watch.Last = last.Interrupted();
            if (dpi != 0) SetThreadDpiAwarenessContext(dpi);
            // Retry an unavailable crop on the next receiver tick. Do not
            // reset the timer on each character or queue overlapping reads.
            Volatile.Write(ref watch.Due, started + interval);
            Interlocked.Exchange(ref running, 0);
        }
    }
}
