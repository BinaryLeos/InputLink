using System.Runtime.InteropServices;
using System.Security.Cryptography;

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

    private sealed record Published(string Digest, Tile[] Tiles);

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
        bool actions, string scope, MixedDraft draft, string pinnedScope = "")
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
        _ = Task.Run(() => Capture(target, watch, actions, scope, transfers));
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
    internal static bool ConfirmLoss(Tile[] previous, Tile[] fresh, ref PendingChange? pending)
    {
        PendingChange? candidate = null;
        if (fresh.Length < previous.Length && fresh.All(n => previous.Any(t => t.Key == n.Key)))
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

    private void Capture(TargetInfo target, Watch watch, bool actions, string scope, Dictionary<int, string> transfers)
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
            var tiles = reader.Previews(target, Live, last?.Tiles, pinned);
            if (!Live() || tiles == null) return;
            if (!target.Mixed)
            {
                if (last != null && !ConfirmLoss(last.Tiles, tiles, ref watch.Pending)) return;
                interval = tiles.Length == 0 ? 280 : 360;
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
            var images = tiles.Select(t =>
            {
                var transfer = "";
                if (tiles.Count(x => x.Fingerprint == t.Fingerprint) == 1)
                {
                    if (transfers.TryGetValue(t.Position, out var known)) files.Remember(scope, t.Fingerprint, known);
                    transfer = files.Recall(scope, t.Fingerprint);
                    if (!used.Add(transfer)) transfer = "";
                }
                return new { pos = t.Position, data = t.Data, imageId = t.Id(stamp.Ticket),
                    canRemove = actions && t.Remove, canPreview = actions && t.Preview, transfer };
            }).ToArray();
            string hash = string.Join(',', images.Select(i => $"{i.imageId}/{i.canRemove}/{i.canPreview}/{i.transfer}"));
            if (!Live()) return;
            if (last?.Digest == hash)
            {
                watch.Last = new Published(hash, tiles);
                return;
            }
            object frame = pinned
                ? new { type = "draftImages", lease = stamp.Lease, id = stamp.Ticket, epoch = stamp.Epoch,
                    revision = stamp.Revision, pinned = true, pinnedScope = stamp.PinnedScope, images }
                : new { type = "draftImages", lease = stamp.Lease, id = stamp.Ticket,
                    epoch = stamp.Epoch, revision = stamp.Revision, images };
            if (Live() && send(frame)) watch.Last = new Published(hash, tiles);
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
