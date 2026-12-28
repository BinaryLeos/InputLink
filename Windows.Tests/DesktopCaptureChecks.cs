using System.Runtime.InteropServices;
using InputLink;

// Both DCs are memory-only. Never acquire a desktop DC or inspect a real monitor.
internal static class DesktopCaptureChecks
{
    [DllImport("gdi32.dll")] private static extern bool SetPixelV(nint dc, int x, int y, uint colour);
    [DllImport("gdi32.dll")] private static extern bool SetWindowOrgEx(nint dc, int x, int y, nint previous);

    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }

    internal static void Run()
    {
        foreach (var (w, h) in new[] { (960, 540), (600, 960), (640, 360), (2, 2) })
            DesktopCaptureSurface.CheckSize(w, h);
        foreach (var (w, h) in new[] { (0, 10), (3, 16), (540, -2), (960, 961), (int.MaxValue, 2) })
        {
            try { DesktopCaptureSurface.CheckSize(w, h); }
            catch (ArgumentOutOfRangeException) { continue; }
            throw new InvalidOperationException("Invalid capture geometry accepted");
        }

        using var source = new DesktopCaptureSurface(0, 48, 20);
        using var dest = new DesktopCaptureSurface(source.DC, 16, 8);
        for (int y = 0; y < 20; y++)
        for (int x = 0; x < 48; x++)
        {
            // COLORREF is 0x00bbggrr. Surround the synthetic monitor with white.
            uint colour = x < 8 || x >= 40 || y < 2 || y >= 18 ? 0xffffffu :
                y < 10 ? x < 24 ? 0xffu : 0xff00u : x < 24 ? 0xff0000u : 0u;
            Check(SetPixelV(source.DC, x, y, colour), "Paint sample");
        }
        Check(SetWindowOrgEx(source.DC, -48, -20, 0), "Negative monitor origin");
        var monitor = new MouseScreen(1, -40, -18, 32, 16);
        var frame = dest.Copy(source.DC, monitor, () => true);
        uint Pixel(int x, int y) => BitConverter.ToUInt32(frame, (x + y * 16) * 4);
        Check(frame.Length == 16 * 8 * 4 && Pixel(1, 1) == 0xffff0000 && Pixel(14, 1) == 0xff00ff00 &&
            Pixel(1, 6) == 0xff0000ff && Pixel(14, 6) == 0xff000000, "Crop, scale and return opaque top-down BGRA");
        for (int i = 0; i < 24; i++)
        {
            var area = monitor with { Left = i % 2 == 0 ? -24 : -40, Width = 16, Height = 8 };
            Check(ReferenceEquals(frame, dest.Copy(source.DC, area, () => true)) &&
                Pixel(5, 4) == (i % 2 == 0 ? 0xff00ff00 : 0xffff0000), "Reuse the buffer without stale pixels");
        }
        foreach (bool revoke in new[] { true, false })
        {
            bool rejected = false;
            try { dest.Copy(revoke ? source.DC : 0, monitor, () => !revoke); }
            catch (InvalidOperationException) { rejected = true; }
            Check(rejected && frame.All(value => value == 0), "Reject revoked or unavailable source and clear bytes");
            dest.Copy(source.DC, monitor, () => true);
        }
        dest.Dispose();
        Check(dest.DC == 0 && frame.All(value => value == 0), "Discard surface and borrowed frame on dispose");
        try { dest.Copy(source.DC, monitor, () => true); }
        catch (ObjectDisposedException) { return; }
        throw new InvalidOperationException("A disposed capture surface accepted a frame");
    }
}
