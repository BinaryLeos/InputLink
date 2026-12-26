using System.Runtime.InteropServices;
using System.Security.Cryptography;

namespace InputLink;

// Image reads may involve dozens of UIA round trips. They must never run on
// the serial text-editing worker or queue behind each other.
internal sealed class DraftImages(CancellationToken stop, Func<object, bool> send)
{
    internal const int ByteLimit = 512 * 1024;
    internal sealed record Tile(int pos, byte[] data);
    private sealed record Stamp(string Lease, string Ticket, string Epoch, int Revision);
    private Stamp? active;
    private Stamp? sent;
    private string digest = "";
    private long due;
    private int running;

    [DllImport("user32.dll")] private static extern nint SetThreadDpiAwarenessContext(nint context);

    internal static bool Eligible(TargetInfo? target, bool requested) =>
        requested && target is { Chat: true, Kind: "text", Snapshot: { } value } &&
        (!target.Mixed || value.Text.Contains('\uFFFC'));

    internal void Reset() => Volatile.Write(ref active, null);

    internal void Observe(TargetInfo? target, bool requested, string lease, string id, string epoch, int revision)
    {
        if (!Eligible(target, requested) || stop.IsCancellationRequested) { Reset(); return; }
        var next = new Stamp(lease, id, epoch, revision);
        if (Volatile.Read(ref active) != next)
        {
            Volatile.Write(ref active, next);
            // Let a new target settle. Revisions driven by typing are coalesced.
            due = Environment.TickCount64 + 100;
        }
        if (Environment.TickCount64 < due || Interlocked.CompareExchange(ref running, 1, 0) != 0) return;
        due = Environment.TickCount64 + 850;
        _ = Task.Run(() => Capture(target!, next));
    }

    private void Capture(TargetInfo target, Stamp stamp)
    {
        bool Live() => !stop.IsCancellationRequested && Volatile.Read(ref active) == stamp;
        nint dpi = 0;
        try
        {
            if (!Live()) return;
            dpi = SetThreadDpiAwarenessContext(-4); // UIA gives physical screen coordinates.
            if (dpi == 0) return;
            using var reader = new FocusEditor(stop);
            Tile[] images;
            try { images = reader.Previews(target, Live); }
            catch (Exception) { images = []; } // A lost or inaccessible preview must not end text sync.
            if (!Live()) return;
            string hash = string.Join(',', images.Select(i => i.pos + "/" +
                Convert.ToHexString(SHA256.HashData(i.data))));
            if (sent == stamp && digest == hash) return;
            // Never send an image to another foreground lease, even if the
            // replacement application happens to contain identical text.
            if (Live() && send(new { type = "draftImages", lease = stamp.Lease, id = stamp.Ticket,
                epoch = stamp.Epoch, revision = stamp.Revision, images }))
            {
                sent = stamp;
                digest = hash;
            }
        }
        finally
        {
            if (dpi != 0) SetThreadDpiAwarenessContext(dpi);
            Interlocked.Exchange(ref running, 0);
        }
    }
}
