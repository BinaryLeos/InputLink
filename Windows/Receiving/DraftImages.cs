using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text.Json.Serialization;

namespace InputLink;

// Slow UIA reads run off the editing thread. Only an explicit, verified image
// command can temporarily take ownership of the receiver's foreground editor.
internal sealed partial class DraftImages(CancellationToken stop, Func<object, bool> send, FileTarget files)
{
    internal const int ByteLimit = 512 * 1024;
    internal sealed record Tile(int Position, byte[] Data, string Key, bool Remove, bool Preview, string? Pixels = null)
    {
        internal long Seen { get; } = Environment.TickCount64;
        internal string? RenderId { get; init; }
        internal string ChildKey { get; init; } = "";
        internal bool Recent => Environment.TickCount64 - Seen < 2400;
        internal bool BySource { get; init; }
        internal PinnedSource? Source { get; init; }
        private string? legacyFingerprint;
        public string Fingerprint => BySource ? Key + "/src/" + (Source?.Key ?? "unknown") :
            legacyFingerprint ??= Key + "/" + Convert.ToHexString(SHA256.HashData(Data)) +
                (Pixels == null ? "" : "/" + Pixels);
        public string Id(string ticket) => Convert.ToHexStringLower(SHA256.HashData(
            Encoding.UTF8.GetBytes($"{ticket}/{Position}/{Fingerprint}/{ChildKey}")))[..32];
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
    internal sealed partial class Raster(int width, int height, byte[] rgb)
    {
        private int Width => width;
        private int Height => height;
        private byte[] Bytes => rgb;
        internal void Clear() => Array.Clear(rgb);
        internal bool? Hover { get; set; }
        internal int? Left { get; set; }
        internal Raster Snapshot() => new(width, height, rgb.ToArray()) { Left = Left, Hover = Hover };

        // Display only, never used for a viewer return, opening, or removal.
        // The same verified Chromium image can slide underneath the pointer.
        // Require an independently measured hover transition and its actual
        // 5% scrim, not just a small average distance between two pictures.
        internal bool Moved(Raster other, bool verified = false)
        {
            if (width != other.Width || height != other.Height || width is < 64 or > 384 ||
                height is < 64 or > 384) return false;
            if (Left.HasValue && other.Left.HasValue && (Left != other.Left || verified) && Translated(other))
                return true;
            if (Hover.HasValue && other.Hover.HasValue && Hover != other.Hover)
            {
                var plain = Hover.Value ? other.Bytes : rgb;
                var dim = Hover.Value ? rgb : other.Bytes;
                int evidence = 0, low = 255, high = 0;
                int margin = Math.Min(width, height) / 10;
                for (int y = margin; y < height - margin; y++)
                for (int x = margin; x < width - margin; x++)
                {
                    if (x >= width * 3 / 4 && y < height / 4) continue;
                    for (int c = (y * width + x) * 3; c < (y * width + x) * 3 + 3; c++)
                    {
                        int value = plain[c];
                        if (Math.Abs(20 * dim[c] - 19 * value - 20) > 40) return false;
                        low = Math.Min(low, value);
                        high = Math.Max(high, value);
                        if (value - dim[c] >= 3) evidence++;
                    }
                }
                return high - low >= 48 && evidence >= width * height / 4;
            }
            return false;
        }

        // Movement can change raster rounding along a straight edge as
        // well as in textured areas. Check every interior channel against
        // the fixed reference. The outer antialiased rim has a separate
        // budget and may not hide changes in the picture itself.
        private bool Translated(Raster other)
        {
            int changed = 0, edge = 0;
            int limit = (width - 8) * (height - 8) * 3 / 50;
            for (int y = 1; y < height - 1; y++)
            for (int x = 1; x < width - 1; x++)
            {
                bool rim = x < 4 || y < 4 || x >= width - 4 || y >= height - 4;
                int p = (y * width + x) * 3;
                for (int c = p; c < p + 3; c++)
                {
                    int d = Math.Abs(rgb[c] - other.Bytes[c]);
                    if (d == 0) continue;
                    if (rim && d > 1)
                    {
                        if (d > 64 || ++edge > (width + height) / 4) return false;
                    }
                    else if (d > 1 || ++changed > limit) return false;
                }
            }
            return true;
        }

        internal bool Repaint(Raster other)
        {
            if (other.Width != width || other.Height != height || width < 12 || height < 12) return false;
            int w = width - 2, h = height - 2, border = Math.Min(12, Math.Min(w, h) / 8);
            int core = (w - 2 * border) * (h - 2 * border) * 3;
            // A 118px tile has 25,392 interior channels. Its 0.05% budget
            // is 12.696 channels, so round once instead of truncating to 12.
            int coreLimit = (core + 1000) / 2000, edgeLimit = (w * h * 3 - core) * 35 / 10000;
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
            if (Near(0, 0) || ScatteredRounding(other, w, h, border, core)) return true;
            int matches = 0;
            for (int y = -1; y <= 1; y++)
            for (int x = -1; x <= 1; x++)
                if ((x != 0 || y != 0) && Near(x, y) && ++matches > 1) return false;
            return matches == 1;
        }

        // A Chromium repaint can round scattered channels up or down one
        // level, sometimes only on one side of a tile. Never combine this
        // extra allowance with positional tolerance or action verification.
        private bool ScatteredRounding(Raster other, int w, int h, int border, int core)
        {
            if (w is < 64 or > 384 || h is < 64 or > 384) return false;
            int inner = 0, edge = 0, total = w * h * 3;
            int limit = Math.Min(512, total * 6 / 1000);
            int xBands = 0, yBands = 0;
            Span<int> vertical = stackalloc int[w];
            vertical.Clear();
            for (int y = 0; y < h; y++)
            {
                int p = ((y + 1) * width + 1) * 3, horizontal = 0, block = 0;
                for (int x = 0; x < w; x++, p += 3)
                {
                    int count = 0;
                    for (int c = p; c < p + 3; c++)
                    {
                        int delta = Math.Abs(rgb[c] - other.Bytes[c]);
                        if (delta > 1) return false;
                        count += delta;
                    }
                    if (count == 0)
                    {
                        horizontal = block = vertical[x] = 0;
                        continue;
                    }
                    if (x < border || x >= w - border || y < border || y >= h - border) edge += count;
                    else inner += count;
                    if (inner > core / 200 || edge > (total - core) / 100 || inner + edge > limit) return false;

                    // Reject solid streaks and filled 3x3 patches even when
                    // the rest of the differences are widely dispersed.
                    if (++horizontal >= 8 || ++vertical[x] >= 8) return false;
                    block = vertical[x] >= 3 ? block + 1 : 0;
                    if (block >= 3) return false;
                    xBands |= 1 << (x * 8 / w);
                    yBands |= 1 << (y * 8 / h);
                }
            }
            static bool Spans(int bands) => (bands & 0x81) == 0x81 &&
                System.Numerics.BitOperations.PopCount((uint)bands) >= 6;
            return Spans(xBands) || Spans(yBands);
        }
    }

    // Only opaque labels, source receipts, digests and bounded in-memory RGB thumbnails
    // survive ordinary focus changes. A verified picker round-trip retains
    // one composer. Take still requires the new live ticket and imageId.
    internal sealed partial class PinnedCache
    {
        private readonly string prefix = Fields.Token();
        private readonly Dictionary<(string Composer, string Source), string> samples = [];
        // At most two fixed RGB thumbnails per verified image, eight
        // buttons' worth. No full-size detail, local IDs or text.
        private sealed record ReferenceImage(string Composer, string Slot, string Source, string Id, Raster Sample,
            string? Pixels = null);
        private readonly List<ReferenceImage> renders = [];
        // The exact thumbnail used for a successful HD request is the
        // authoritative display reference. Two earlier, incidental paints
        // can both match a subsequent layout pass. They cannot supersede it.
        private readonly List<ReferenceImage> viewed = [];

        internal void Viewed(string composer, Tile tile, Raster? sample, Func<bool> live)
        {
            if (!SourceCache || sample == null || tile.RenderId == null || tile.ChildKey.Length == 0) return;
            string slot = Slot(composer, tile.Key);
            lock (renders)
            {
                if (!live()) return;
                ForgetViews(v => v.Slot == slot);
                if (viewed.Count == 8)
                {
                    viewed[0].Sample.Clear();
                    viewed.RemoveAt(0);
                }
                viewed.Add(new(composer, slot, Slot(slot, tile.ChildKey), tile.RenderId, sample, tile.Pixels));
            }
        }

        private void ForgetViews(Predicate<ReferenceImage> expired) => viewed.RemoveAll(item =>
        {
            if (!expired(item)) return false;
            item.Sample.Clear();
            return true;
        });
        private sealed record Origin(string Composer, string Slot, string Child, string Render,
            string Exact, ImageSourceProof Proof, string Pixels, Raster? Original);
        private readonly List<Origin> origins = [];
        private void ForgetOrigins(Predicate<Origin> expired) => origins.RemoveAll(item =>
        {
            if (!expired(item)) return false;
            item.Original?.Clear();
            return true;
        });
        internal bool SourceCache { get; }
        internal bool PinnedStrip { get; private init; }
        private PinnedCache(bool sourceCache) { SourceCache = sourceCache; }

        internal static PinnedCache? Negotiate(JsonElement message, bool pinned, bool actions,
            DiskConflicts? conflicts = null) =>
            pinned && actions && message.Str("type") == "ready" && message.Str("lease").Ticket() &&
            message.Flag("pinnedCache") ? new(message.Flag("sourceCache"))
                {
                    SourceIdentity = message.Flag("sourceIdentity"),
                    PinnedStrip = message.Flag("pinnedStrip") && message.Flag("sourceIdentity") && message.Flag("diskCache"),
                    Disk = message.Flag("sourceIdentity") && message.Flag("diskCache")
                        ? conflicts ?? new DiskConflicts() : null
                } : null;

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

        // Use the original transfer receipt only after a unique insertion.
        // The same bytes can be pasted twice. Each occurrence has its own
        // transfer, button and child. An action ID is never restored here.
        internal void Bind(string composer, Tile tile, ImageSourceProof proof, Func<bool> live, Raster? capture = null)
        {
            if (!SourceCache || tile.Position != -1 || tile.ChildKey.Length == 0 ||
                tile.RenderId == null || tile.Pixels == null) return;
            string slot = Slot(composer, tile.Key);
            lock (renders)
            {
                if (!live() || origins.Any(o => o.Proof.Transfer == proof.Transfer)) return;
                ForgetOrigins(o => o.Slot == slot);
                if (origins.Count >= 8)
                {
                    origins[0].Original?.Clear();
                    origins.RemoveAt(0);
                }
                // The phone can open its original without requesting a desktop
                // preview. Anchor the actual verified paste, even when both
                // ordinary render slots were occupied by loading animations.
                origins.Add(new(composer, slot, Slot(slot, tile.ChildKey), tile.RenderId,
                    Detail(composer, tile), proof, tile.Pixels, capture?.Snapshot()));
            }
        }

        internal Dictionary<string, ImageSourceProof>? Sources(string composer, Tile[] tiles, bool partial,
            Func<bool> live)
        {
            if (!SourceCache) return null;
            lock (renders)
            {
                if (!live() || origins.Count == 0) return null;
                Dictionary<string, ImageSourceProof> result = [];
                var present = new HashSet<string>();
                foreach (var tile in tiles)
                {
                    if (tile.Position != -1 || tile.ChildKey.Length == 0) continue;
                    string slot = Slot(composer, tile.Key);
                    var binding = origins.Find(o => o.Composer == composer && o.Slot == slot);
                    if (binding == null || binding.Child != Slot(slot, tile.ChildKey)) continue;
                    present.Add(slot);
                    // A transient hover can change the picture. The receipt
                    // stays parked until the verified rendering returns.
                    // If the render sample was evicted, exact original RGB
                    // and JPEG bytes on this same child still identify it.
                    if ((tile.RenderId == binding.Render || Detail(composer, tile) == binding.Exact) &&
                        tiles.Count(t => t.Key == tile.Key) == 1)
                        result.Add(tile.Key, binding.Proof);
                }
                if (!partial) ForgetOrigins(o => o.Composer == composer && !present.Contains(o.Slot));
                return result;
            }
        }

        internal Alignment Reference(string composer, string key, string child = "")
        {
            var source = Slot(Slot(composer, key), child);
            lock (renders)
                return new(samples.GetValueOrDefault((composer, source))) { Sample = true };
        }

        internal void ClearRenders() => KeepOnly(null);

        internal void KeepOnly(string? composer)
        {
            lock (renders)
            {
                receipts.RemoveAll(r => r.Composer != composer);
                ResetStrip();
                lastConflicts = null;
                filePaste = null;
                foreach (var k in fileReceipts.Keys.Where(k => k.Composer != composer).ToArray()) fileReceipts.Remove(k);
                foreach (var k in occurrences.Keys.Where(k => k.Composer != composer).ToArray()) occurrences.Remove(k);
                foreach (var key in strips.Keys.Where(k => k != composer).ToArray()) strips.Remove(key);
                ForgetOrigins(o => o.Composer != composer);
                ForgetViews(v => v.Composer != composer);
                foreach (var key in samples.Keys.Where(k => k.Composer != composer).ToArray()) samples.Remove(key);
                renders.RemoveAll(item =>
                {
                    if (item.Composer == composer) return false;
                    item.Sample.Clear();
                    return true;
                });
            }
        }

        internal string? Render(string composer, string key, string child, Raster? sample, Func<bool> live,
            bool remember = true, Tile? display = null)
        {
            if (sample == null || child.Length == 0) return null;
            string slot = Slot(composer, key);
            string source = Slot(slot, child);
            lock (renders)
            {
                if (!live()) return null;
                var prior = renders.Where(r => r.Slot == slot).ToArray();
                if (remember && SourceCache)
                {
                    var receipt = origins.Find(o => o.Slot == slot && o.Child == source);
                    if (receipt?.Original is { } fixedUpload &&
                        (fixedUpload.Repaint(sample) || fixedUpload.Moved(sample, verified: true) ||
                         fixedUpload.UploadTranslation(sample))) return receipt.Render;
                    var verified = viewed.Find(v => v.Source == source);
                    if (verified != null && (verified.Sample.Repaint(sample) ||
                        verified.Sample.Moved(sample, verified: true))) return verified.Id;
                    var original = receipt is { Original: null } ? prior.FirstOrDefault(r => r.Id == receipt.Render) : null;
                    if (original != null && (original.Sample.Repaint(sample) ||
                        original.Sample.Moved(sample, verified: true))) return original.Id;
                }
                var matches = prior.Where(r => r.Source == source && r.Sample.Repaint(sample)).ToArray();
                if (matches.Length == 1) return matches[0].Id;
                if (!remember) return null;
                if (matches.Length == 0)
                {
                    var moved = prior.Where(r => r.Source == source && r.Sample.Moved(sample)).ToArray();
                    if (moved.Length == 1) return moved[0].Id;
                }
                if (prior.Length == 2)
                {
                    // Both fixed references are occupied or ambiguous. Give
                    // only this exact RGB + JPEG pair a display label. Scope
                    // it to the current reference lifetime and image child.
                    // This never adds a sample or verifies a viewer return.
                    if (display is not { Position: -1, Pixels.Length: > 0, Data.Length: > 0 } ||
                        display.Key != key || display.ChildKey != child) return null;
                    return display.Id($"{prefix}/exact/{source}/{prior[0].Id}");
                }
                if (renders.Count == 16)
                {
                    renders[0].Sample.Clear();
                    renders.RemoveAt(0);
                }
                string id = Guid.NewGuid().ToString("N");
                renders.Add(new ReferenceImage(composer, slot, source, id, sample));
                return id;
            }
        }

        internal void Remember(string key, Tile[] tiles, Func<bool>? live = null)
        {
            string composer = Composer(key);
            lock (renders)
            {
                // An in-flight worker cannot repopulate a paused cache.
                if (live != null && !live()) return;
                foreach (var tile in tiles)
                {
                    if (tile.Pixels == null) continue;
                    var source = (composer, Slot(Slot(composer, tile.Key), tile.ChildKey));
                    if (!samples.ContainsKey(source) && samples.Count >= 32) samples.Remove(samples.Keys.First());
                    samples[source] = tile.Pixels;
                }
            }
        }
    }

    private sealed record Image(int pos, byte[] data, string imageId, bool canRemove, bool canPreview,
        string transfer, [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? detailId,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? slotId,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? renderId,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? contentSha256,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? sourceId = null,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] string? diskId = null,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)] bool diskConflict = false,
        [property: JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)] int? stripIndex = null)
    {
        public override string ToString() => nameof(Image);
    }

    private sealed record Published(string Digest, Tile[] Tiles, bool Partial, Confirmation? Stability, Strip? Page = null)
    {
        internal Published Interrupted() => Partial && Stability != null ? this with { Stability = null } : this;
    }

    // A watch lives only while its exact editor and foreground lease are valid.
    // Only negotiated pinned images survive text edits. The latest stamp is
    // still required for actions. Source-aware clients recheck the live source.
    private sealed class Watch(Stamp stamp)
    {
        internal volatile Stamp Latest = stamp;
        internal volatile Published? Last;
        internal PastedImage.Pin? Preferred;
        internal long Due;
        internal PendingChange? Pending;
    }

    private volatile Watch? active;
    private sealed record Paste(string Ticket, string Scope, string Key, string Transfer, long Deadline);
    private Paste? paste;
    private PastedImage? sourcePaste;
    private int running;

    [DllImport("user32.dll")] internal static extern nint SetThreadDpiAwarenessContext(nint context);

    internal static bool Eligible(TargetInfo? target, bool requested) =>
        requested && target is { Chat: true, Kind: "text", Snapshot: { } value } &&
        (!target.Mixed || value.Text.Contains('\uFFFC'));

    internal void Reset()
    {
        active = null;
        Interlocked.Exchange(ref paste, null);
        Interlocked.Exchange(ref sourcePaste, null);
    }

    internal void Pasted(string ticket, string scope, string key, string transfer) =>
        Interlocked.Exchange(ref paste, new Paste(ticket, scope, key, transfer, Environment.TickCount64 + 2000));

    internal void Pasted(PastedImage image) => Interlocked.Exchange(ref sourcePaste, image);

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
        var resumed = new Watch(current) { Last = last.Interrupted(), Preferred = watch.Preferred };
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
        Func<Tile, string> transfer, out string hash, bool partial = false, Func<bool>? live = null,
        Dictionary<string, Raster>? captures = null, PastedImage.Pin[]? strip = null, Action<Strip>? describe = null)
    {
        bool pinned = stamp.PinnedScope.Length != 0;
        string? composer = pinned && !target.Mixed && Eligible(target, actions) ? cache?.Composer(target.Key) : null;
        bool identity = composer != null && cache!.SourceIdentity;
        bool disk = identity && cache!.DiskCache;
        var page = disk && cache!.PinnedStrip && (live == null || live())
            ? Strip.Describe(composer!, stamp.PinnedScope, strip, tiles) : null;
        var bindings = identity ? cache!.Resolve(composer!, tiles, partial, live ?? (() => true), strip) : null;
        var labels = composer == null || identity ? null : cache!.Display(composer, tiles, partial, live ?? (() => true), captures);
        var sources = composer == null || identity ? null : cache!.Sources(composer, tiles, partial, live ?? (() => true));
        var images = tiles.Select((t, index) =>
        {
            if (bindings != null)
            {
                var bound = bindings.GetValueOrDefault(t.Key);
                return new Image(t.Position, t.Data, t.Id(stamp.Ticket),
                    bound != null && actions && t.Remove, bound != null && actions && t.Preview,
                    bound?.Proof?.Transfer ?? "", null, null, null, bound?.Proof?.ContentSha256, bound?.Id,
                    bound?.DiskId, bound?.DiskConflict == true,
                    page == null ? null : Array.IndexOf(page.Pins, new PastedImage.Pin(t.Key, t.ChildKey)));
            }
            var proof = sources?.GetValueOrDefault(t.Key);
            var label = labels?[index];
            if (label?.Withhold == true) proof = null;
            return new Image(t.Position, t.Data, t.Id(stamp.Ticket),
                actions && t.Remove, actions && t.Preview, label?.Withhold == true ? "" : proof?.Transfer ?? transfer(t),
                composer == null ? null : cache!.Detail(composer, t),
                composer == null ? null : label?.Slot ?? cache!.Slot(composer, t.Key),
                composer == null ? null : label?.Render ?? t.RenderId, proof?.ContentSha256);
        }).ToArray();
        hash = string.Join(',', images.Select(i =>
            $"{i.imageId}/{i.canRemove}/{i.canPreview}/{i.transfer}/{i.slotId}/{i.renderId}/{i.contentSha256}/{i.sourceId}"));
        // A loading placeholder can finish painting after the src is present.
        // Only the transport's unchanged-frame check includes the JPEG. It
        // must never affect a source ID, receipt, action or cache decision.
        if (identity)
            hash += "/" + string.Join(',', images.Select(i => Convert.ToHexString(SHA256.HashData(i.data))));
        if (disk)
            hash += "/disk/" + string.Join(',', images.Select(i => $"{i.diskId}/{i.diskConflict}"));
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
                if (identity) frame["sourceIdentity"] = true;
                if (disk) frame["diskCache"] = true;
                if (page != null)
                {
                    frame["pinnedStrip"] = true;
                    frame["pinnedTotal"] = page.Pins.Length;
                    frame["stripId"] = page.Id;
                    // Hidden additions can leave every visible image unchanged.
                    hash += "/strip/" + page.Id + "/" + string.Join(',', images.Select(i => i.stripIndex));
                    describe?.Invoke(page);
                }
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
            var source = Volatile.Read(ref sourcePaste);
            Dictionary<string, Raster>? upload = caching && cache!.SourceCache && !cache.SourceIdentity ? new() : null;
            var tiles = reader.Previews(target, Live, caching ? null : last?.Tiles, pinned, caching ? cache : null,
                upload, watch.Preferred);
            bool partial = caching && reader.PinnedPartial;
            // Never turn a partial order into compacted image indices.
            // ConfirmLoss waits for a second miss before hiding obsolete
            // actions. A partial empty frame cannot evict uploaded originals.
            if (caching && cache!.PinnedStrip && reader.VerifiedStrip == null)
            {
                tiles = [];
                partial = true;
            }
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
            if (caching && source != null && Live() &&
                source.Observe(stamp.Ticket, scope, tiles, !reader.PinnedPartial, Environment.TickCount64,
                    out var confirmed) &&
                Interlocked.CompareExchange(ref sourcePaste, null, source) == source && confirmed != null)
                cache!.Bind(cache.Composer(target.Key), confirmed, source.Proof, Live, upload!.GetValueOrDefault(confirmed.Key));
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
            Strip? page = null;
            var frame = Frame(stamp, target, tiles, actions, cache, Transfer, out var hash, partial, Live, upload,
                reader.VerifiedStrip, value => page = value);
            if (!Live()) return;
            if (last?.Digest == hash || Live() && send(frame))
            {
                watch.Last = new Published(hash, tiles, partial, stability, page);
                published = true;
                if (caching && !cache!.SourceIdentity) cache.Remember(target.Key, tiles, Live);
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
