using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text.Json.Serialization;

namespace InputLink;

// Slow UIA reads run off the editing thread. Only an explicit, verified image
// command can temporarily take ownership of the receiver's foreground editor.
internal sealed class DraftImages(CancellationToken stop, Func<object, bool> send, FileTarget files)
{
    internal const int ByteLimit = 512 * 1024;
    internal sealed record Tile(int Position, byte[] Data, string Key, bool Remove, bool Preview)
    {
        internal long Seen { get; } = Environment.TickCount64;
        internal bool Recent => Environment.TickCount64 - Seen < 2400;
        public string Fingerprint { get; } = Key + "/" + Convert.ToHexString(SHA256.HashData(Data));
        public string Id(string ticket) => Convert.ToHexStringLower(SHA256.HashData(
            Encoding.UTF8.GetBytes($"{ticket}/{Position}/{Fingerprint}")))[..32];
        public override string ToString() => nameof(Tile);
    }
    internal sealed record Stamp(string Lease, string Ticket, string Epoch, int Revision, string PinnedScope)
    {
        internal bool Matches(Stamp next) => this == next || PinnedScope.Length > 0 &&
            Lease == next.Lease && Ticket == next.Ticket && PinnedScope == next.PinnedScope;
    }

    // A fresh private prefix per ready allows an exact re-match without
    // retaining editor keys, thumbnails or text across focus changes. These
    // labels are output only. Take still requires the live ticket and imageId.
    internal sealed class PinnedCache
    {
        private readonly string prefix = Fields.Token();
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
    }

    private sealed record Image(int pos, byte[] data, string imageId, bool canRemove, bool canPreview,
        string transfer, [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? detailId)
    {
        public override string ToString() => nameof(Image);
    }

    private sealed record Published(string Digest, Tile[] Tiles, bool Partial);

    // A watch lives only while its exact editor and foreground lease are valid.
    // Only negotiated pinned images survive text edits. The latest stamp is
    // still required for actions, and the pixels are checked again at use.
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
        if (!Eligible(target, requested) || stop.IsCancellationRequested) { Reset(); return; }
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
        var resumed = new Watch(current) { Last = last };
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

    // A viewer transition can temporarily hide an image, tint the same
    // button's pixels or make its preview pattern unavailable. Confirm these
    // changes on the next read before invalidating the phone's detail. New
    // buttons are published immediately. Actions always recheck exact pixels.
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

    internal static object Frame(Stamp stamp, TargetInfo target, Tile[] tiles, bool actions, PinnedCache? cache,
        Func<Tile, string> transfer, out string hash, bool partial = false)
    {
        bool pinned = stamp.PinnedScope.Length != 0;
        string? composer = pinned && !target.Mixed && Eligible(target, actions) ? cache?.Composer(target.Key) : null;
        var images = tiles.Select(t => new Image(t.Position, t.Data, t.Id(stamp.Ticket),
            actions && t.Remove, actions && t.Preview, transfer(t),
            composer == null ? null : cache!.Detail(composer, t))).ToArray();
        hash = string.Join(',', images.Select(i => $"{i.imageId}/{i.canRemove}/{i.canPreview}/{i.transfer}"));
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
        try
        {
            if (!Live()) return;
            dpi = SetThreadDpiAwarenessContext(-4);
            if (dpi == 0) return;
            using var reader = new FocusEditor(stop);
            var last = watch.Last;
            bool pinned = watch.Latest.PinnedScope.Length > 0;
            bool caching = pinned && actions && cache != null;
            var tiles = reader.Previews(target, Live, caching ? null : last?.Tiles, pinned);
            bool partial = caching && reader.PinnedPartial;
            if (partial && tiles == null) tiles = [];
            if (!Live() || tiles == null) return;
            if (!target.Mixed)
            {
                var previous = last is { Partial: true, Tiles.Length: 0 } ? null : last?.Tiles;
                if (!ConfirmLoss(previous, tiles, ref watch.Pending, confirmInitialEmpty: caching)) return;
                interval = partial && last?.Partial != true ? 0 : tiles.Length == 0 ? 280 : 360;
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
            if (last?.Digest == hash)
            {
                watch.Last = new Published(hash, tiles, partial);
                return;
            }
            if (Live() && send(frame)) watch.Last = new Published(hash, tiles, partial);
        }
        catch (Exception) { /* A temporary UIA or render failure is not an empty draft. */ }
        finally
        {
            if (dpi != 0) SetThreadDpiAwarenessContext(dpi);
            // Retry an unavailable crop on the next receiver tick. Do not
            // reset the timer on each character or queue overlapping reads.
            Volatile.Write(ref watch.Due, started + interval);
            Interlocked.Exchange(ref running, 0);
        }
    }
}
