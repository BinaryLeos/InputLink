using System.Buffers.Binary;
using System.Diagnostics;

namespace InputLink;

internal readonly record struct DesktopFormat(int Width, int Height, int Bitrate)
{
    internal static DesktopFormat Fit(MouseScreen screen, bool low)
    {
        int longest = Math.Max(screen.Width, screen.Height);
        double scale = Math.Min(1, (low ? 640d : 960d) / longest);
        int FitSide(int side) => 2 * (int)Math.Round(side * scale / 2);
        int w = FitSide(screen.Width), h = FitSide(screen.Height);
        if (w < 64 || h < 64 || Math.Max(w,h) > 960) throw new InvalidDataException();
        return new(w, h, low ? 800_000 : 1_800_000);
    }
}

// Times are measured on one clock, from enqueueing a complete access unit until the phone
// displays it. Limit outstanding frames before capture instead of dropping H.264 references.
internal sealed class DesktopRate(bool low)
{
    internal bool Low { get; private set; } = low;
    private long windowStart, changed, lastSample;
    private int slow, samples, healthy;
    internal void Observe(long now, long latency)
    {
        if (now < 1200 || now < changed + 1000) return; // decoder cold start
        if (Low)
        {
            // A single delayed render should not hold a recovered link at 360p indefinitely.
            if (samples == 0 || now - lastSample > 350)
            {
                windowStart = now;
                samples = healthy = 0;
            }
            lastSample = now;
            samples++;
            // Decode and display alone can cost two frames plus a refresh interval.
            if (latency <= 90) healthy++;
            if (now - windowStart < 8000) return;
            bool recovered = healthy * 10 >= samples * 9 && latency < 110;
            samples = 0;
            if (!recovered) return;
        }
        else
        {
            slow = latency >= 110 ? slow + 1 : Math.Max(0, slow - 1);
            if (slow < 4) return;
        }
        Low = !Low;
        changed = now;
        slow = 0;
    }
}

internal interface IDesktopSource : IDisposable
{
    byte[]? Next(Func<bool> active);
}

internal sealed class DesktopSource : IDesktopSource
{
    private readonly DesktopCapture capture;
    private readonly DesktopEncoder encoder;
    internal DesktopSource(MouseScreen screen, string display, DesktopFormat format)
    {
        capture = new(screen, format.Width, format.Height, display);
        try { encoder = new(format.Width, format.Height, format.Bitrate); }
        catch { capture.Dispose(); throw; }
    }
    public byte[]? Next(Func<bool> active)
    {
        byte[] pixels = capture.Grab();
        return active() ? encoder.Encode(pixels) : null;
    }
    public void Dispose()
    {
        try { encoder.Dispose(); } finally { capture.Dispose(); }
    }
}

// Runs on its own MTA thread. The control socket never waits for capture, encode or a video write.
internal sealed class DesktopStream(MouseScreen screen, bool low, Func<bool> active,
    Func<DesktopFormat, IDesktopSource> open)
{
    private readonly DesktopRate rate = new(low);
    private readonly Stopwatch clock = new();
    private readonly long[] times = new long[8];
    private int sent, ack;
    private Task? acknowledgements;

    private async Task ReadAcks(Stream stream, CancellationTokenSource stop)
    {
        byte[] buf = new byte[4];
        try
        {
            while (true)
            {
                await stream.ReadExactlyAsync(buf, stop.Token).ConfigureAwait(false);
                int seq = BinaryPrimitives.ReadInt32BigEndian(buf);
                if (seq <= ack || seq > Volatile.Read(ref sent)) break;
                Volatile.Write(ref ack, seq);
            }
        }
        catch (Exception) { /* This connection is expendable. */ }
        finally { stop.Cancel(); }
    }

    internal void Run(Stream stream, CancellationToken token)
    {
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(token);
        acknowledgements = ReadAcks(stream, stop);
        IDesktopSource? source = null;
        DesktopFormat format = default;
        try
        {
            clock.Start();
            int sampled = 0, formatStart = 0;
            long next = 0;
            byte[] header = new byte[16];
            while (!stop.IsCancellationRequested && active())
            {
                long now = clock.ElapsedMilliseconds;
                int received = Volatile.Read(ref ack);
                if (received > sampled)
                {
                    rate.Observe(now, now - times[received % times.Length]);
                    sampled = received;
                }
                // The phone discards its old decoder on a size change. Those frames can
                // no longer be acknowledged. Give the new decoder its own startup window.
                int confirmed = Math.Max(received, formatStart);
                if (sent - confirmed >= 5)
                {
                    if (now - times[(confirmed + 1) % times.Length] > (confirmed == formatStart ? 3000 : 1250)) break;
                    stop.Token.WaitHandle.WaitOne(5);
                    continue;
                }
                long wait = next - clock.ElapsedTicks;
                if (wait > 0)
                {
                    stop.Token.WaitHandle.WaitOne(Math.Max(1, (int)(wait * 1000 / Stopwatch.Frequency)));
                    continue;
                }
                long tick = Stopwatch.Frequency / 30;
                next = Math.Max(next + tick, clock.ElapsedTicks + tick / 2);
                DesktopFormat size = DesktopFormat.Fit(screen, rate.Low);
                if (source == null || size != format)
                {
                    source?.Dispose();
                    source = null;
                    format = size;
                    sampled = formatStart = sent;
                    source = open(size); // new encoder begins with fresh SPS/PPS and IDR
                }
                if (!active() || stop.IsCancellationRequested) break;
                var data = source.Next(active);
                if (data == null) continue;
                if (data.Length is < 5 or > 1048576 || !active() || stop.IsCancellationRequested) break;
                int seq = checked(sent + 1);
                BinaryPrimitives.WriteInt32BigEndian(header, seq);
                BinaryPrimitives.WriteInt32BigEndian(header.AsSpan(4), size.Width);
                BinaryPrimitives.WriteInt32BigEndian(header.AsSpan(8), size.Height);
                BinaryPrimitives.WriteInt32BigEndian(header.AsSpan(12), data.Length);
                times[seq % times.Length] = clock.ElapsedMilliseconds;
                Volatile.Write(ref sent, seq);
                stop.CancelAfter(1250);
                stream.WriteAsync(header.AsMemory(), stop.Token).AsTask().GetAwaiter().GetResult();
                stream.WriteAsync(data.AsMemory(), stop.Token).AsTask().GetAwaiter().GetResult();
                stop.CancelAfter(Timeout.Infinite);
            }
        }
        finally
        {
            stop.Cancel();
            source?.Dispose();
            acknowledgements.GetAwaiter().GetResult();
        }
    }
}
