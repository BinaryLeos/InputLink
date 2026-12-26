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
        public string Fingerprint { get; } = Key + "/" + Convert.ToHexString(SHA256.HashData(Data));
        public string Id(string ticket) => Convert.ToHexStringLower(SHA256.HashData(
            Encoding.UTF8.GetBytes($"{ticket}/{Position}/{Fingerprint}")))[..32];
        public override string ToString() => nameof(Tile);
    }
    private sealed record Stamp(string Lease, string Ticket, string Epoch, int Revision);
    private sealed record Published(Stamp Stamp, string Digest, Tile[] Tiles);
    private Stamp? active;
    private Published? published;
    private long due;
    private int running;

    [DllImport("user32.dll")] internal static extern nint SetThreadDpiAwarenessContext(nint context);

    internal static bool Eligible(TargetInfo? target, bool requested) =>
        requested && target is { Chat: true, Kind: "text", Snapshot: { } value } &&
        (!target.Mixed || value.Text.Contains('\uFFFC'));

    internal void Reset()
    {
        Volatile.Write(ref active, null);
        Volatile.Write(ref published, null);
    }

    internal void Observe(TargetInfo? target, bool requested, string lease, string id, string epoch, int revision,
        bool actions, string scope, MixedDraft draft)
    {
        if (!Eligible(target, requested) || stop.IsCancellationRequested) { Reset(); return; }
        var next = new Stamp(lease, id, epoch, revision);
        var previous = Volatile.Read(ref active);
        if (previous != next)
        {
            Volatile.Write(ref active, next);
            due = Math.Min(due, Environment.TickCount64 + 60);
        }
        else next = previous;
        if (Environment.TickCount64 < due || Interlocked.CompareExchange(ref running, 1, 0) != 0) return;
        due = Environment.TickCount64 + 690;
        var transfers = draft.Transfers();
        _ = Task.Run(() => Capture(target!, next, actions, scope, transfers));
    }

    internal Tile? Take(JsonElement msg, string lease, string ticket, string epoch, int revision, bool remove)
    {
        if (msg.Str("lease") != lease || msg.Str("id") != ticket || msg.Str("epoch") != epoch ||
            msg.Num("revision") != revision || !Guid.TryParseExact(msg.Str("request"), "D", out _)) return null;
        var last = Volatile.Read(ref published);
        if (last == null || last.Stamp != new Stamp(lease, ticket, epoch, revision) ||
            !ReferenceEquals(last.Stamp, Volatile.Read(ref active))) return null;
        var result = last.Tiles.SingleOrDefault(t => t.Id(ticket) == msg.Str("imageId"));
        if (result == null || !(remove ? result.Position == -1 && result.Remove : result.Preview)) return null;
        Reset();
        return result;
    }

    // Missing or obscured pixels are not a deletion. Keep the last verified
    // inline preview while this exact draft remains current. An empty pinned
    // list from a successful, repeated read is an authoritative change.
    internal static Tile[] Merge(Tile[] previous, Tile[] fresh) =>
        fresh.Length == 0 || fresh[0].Position < 0 ? fresh :
        fresh.Concat(previous.Where(t => t.Position >= 0 && !fresh.Any(n => n.Position == t.Position)))
            .Take(8).OrderBy(t => t.Position).ToArray();

    private void Capture(TargetInfo target, Stamp stamp, bool actions, string scope, Dictionary<int, string> transfers)
    {
        bool Live() => !stop.IsCancellationRequested && ReferenceEquals(Volatile.Read(ref active), stamp);
        nint dpi = 0;
        try
        {
            if (!Live()) return;
            dpi = SetThreadDpiAwarenessContext(-4);
            if (dpi == 0) return;
            using var reader = new FocusEditor(stop);
            var tiles = reader.Previews(target, Live);
            if (!Live() || tiles == null) return;
            var last = Volatile.Read(ref published);
            if (last?.Stamp == stamp && target.Mixed)
            {
                var merged = Merge(last.Tiles, tiles);
                if (merged.Sum(t => t.Data.Length) <= ByteLimit) tiles = merged;
            }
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
            if (last?.Stamp == stamp && last.Digest == hash && ReferenceEquals(last.Stamp, stamp)) return;
            if (Live() && send(new { type = "draftImages", lease = stamp.Lease, id = stamp.Ticket,
                epoch = stamp.Epoch, revision = stamp.Revision, images }) && Live())
                Volatile.Write(ref published, new Published(stamp, hash, tiles));
        }
        catch (Exception) { /* A temporary UIA or render failure is not an empty draft. */ }
        finally
        {
            if (dpi != 0) SetThreadDpiAwarenessContext(dpi);
            Interlocked.Exchange(ref running, 0);
        }
    }
}
