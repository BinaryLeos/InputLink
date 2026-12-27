using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace InputLink;

// The caller has already proved that this rectangle belongs to a draft image.
// Read just its interior, never the complete window or the desktop. Fail closed
// if the foreground changes, a popup overlaps the crop, or the tile is clipped.
internal static class VisibleTile
{
    [StructLayout(LayoutKind.Sequential)]
    private struct Bounds { public int Left, Top, Right, Bottom; }
    [StructLayout(LayoutKind.Sequential)]
    private struct Pixel(int x, int y) { public int X = x, Y = y; }
    [DllImport("user32.dll")] private static extern nint GetForegroundWindow();
    [DllImport("user32.dll")] private static extern bool GetCursorPos(out Pixel point);
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(nint handle);
    [DllImport("user32.dll")] private static extern bool IsIconic(nint handle);
    [DllImport("user32.dll")] private static extern nint GetWindow(nint handle, uint which);
    [DllImport("user32.dll")] private static extern bool GetClientRect(nint handle, out Bounds rect);
    [DllImport("user32.dll")] private static extern bool ClientToScreen(nint handle, ref Pixel point);
    [DllImport("user32.dll")] private static extern bool GetWindowRect(nint handle, out Bounds rect);
    [DllImport("user32.dll")] private static extern bool GetWindowDisplayAffinity(nint handle, out uint affinity);
    [DllImport("user32.dll")] private static extern nint MonitorFromPoint(Pixel point, uint flags);
    [DllImport("user32.dll")] private static extern nint WindowFromPoint(Pixel point);
    [DllImport("user32.dll")] private static extern nint GetAncestor(nint child, uint which);
    [DllImport("user32.dll")] private static extern nint GetDC(nint handle);
    [DllImport("user32.dll")] private static extern int ReleaseDC(nint handle, nint dc);
    [DllImport("dwmapi.dll")] private static extern int DwmGetWindowAttribute(nint hwnd, int key, out int value, int size);
    [DllImport("gdi32.dll")] private static extern nint CreateCompatibleDC(nint dc);
    [DllImport("gdi32.dll")] private static extern nint CreateCompatibleBitmap(nint dc, int width, int height);
    [DllImport("gdi32.dll")] private static extern bool DeleteDC(nint dc);
    [DllImport("gdi32.dll")] private static extern bool DeleteObject(nint value);
    [DllImport("gdi32.dll")] private static extern nint SelectObject(nint dc, nint value);
    [DllImport("gdi32.dll")] private static extern bool BitBlt(nint dest, int dx, int dy, int width, int height,
        nint source, int x, int y, uint op);

    private static Int32Rect Crop(Rect area, bool detail)
    {
        int edge = detail ? 5120 : 2048;
        if (area.IsEmpty || !(area.Width >= 12 && area.Width <= edge && area.Height >= 12 && area.Height <= edge &&
            area.Width * area.Height <= 13_000_000 && Math.Abs(area.X) < 1000000 && Math.Abs(area.Y) < 1000000))
            return Int32Rect.Empty;
        int x = (int)Math.Ceiling(area.Left), y = (int)Math.Ceiling(area.Top);
        return new Int32Rect(x, y, (int)Math.Floor(area.Right) - x, (int)Math.Floor(area.Bottom) - y);
    }

    private static bool Inside(nint hwnd, Int32Rect r)
    {
        nint monitor = MonitorFromPoint(new Pixel(r.X, r.Y), 0);
        bool At(int x, int y)
        {
            var p = new Pixel(x, y);
            return monitor != 0 && MonitorFromPoint(p, 0) == monitor && GetAncestor(WindowFromPoint(p), 2) == hwnd;
        }
        int right = r.X + r.Width - 1, bottom = r.Y + r.Height - 1;
        return At(r.X, r.Y) && At(right, r.Y) && At(r.X, bottom) && At(right, bottom) &&
            At(r.X + r.Width / 2, r.Y + r.Height / 2);
    }

    // Each pass only removes candidates. A hidden tile cannot become eligible
    // again during this batch, even if the overlay goes away between passes.
    private static bool Visible(nint hwnd, Int32Rect[] crops)
    {
        var origin = new Pixel(0, 0);
        if (hwnd == 0 || GetForegroundWindow() != hwnd || !IsWindowVisible(hwnd) || IsIconic(hwnd) ||
            !GetClientRect(hwnd, out var client) || !ClientToScreen(hwnd, ref origin) ||
            GetWindowDisplayAffinity(hwnd, out uint affinity) && affinity != 0) return false;

        for (int i = 0; i < crops.Length; i++)
        {
            var r = crops[i];
            if (r.X < origin.X || r.Y < origin.Y || r.X + r.Width > origin.X + client.Right ||
                r.Y + r.Height > origin.Y + client.Bottom) crops[i] = Int32Rect.Empty;
        }

        // Inspect all higher windows once, including transparent overlays which
        // WindowFromPoint misses. Fail closed on cycles, not on busy desktops.
        HashSet<nint> seen = [hwnd];
        for (nint above = GetWindow(hwnd, 3); above != 0; above = GetWindow(above, 3))
        {
            if (!seen.Add(above)) return false;
            if (!IsWindowVisible(above) || IsIconic(above)) continue;
            if (!GetWindowRect(above, out var other)) return false;
            for (int i = 0; i < crops.Length; i++)
            {
                var r = crops[i];
                if (r.IsEmpty || other.Left >= r.X + r.Width || other.Right <= r.X ||
                    other.Top >= r.Y + r.Height || other.Bottom <= r.Y) continue;
                if (DwmGetWindowAttribute(above, 14, out int cloaked, 4) == 0 && cloaked != 0) break;
                crops[i] = Int32Rect.Empty;
            }
        }
        for (int i = 0; i < crops.Length; i++)
            if (!crops[i].IsEmpty && !Inside(hwnd, crops[i])) crops[i] = Int32Rect.Empty;
        return crops.Any(r => !r.IsEmpty) && GetForegroundWindow() == hwnd;
    }

    internal static byte[]? Read(nint hwnd, Rect area, bool detail = false) =>
        Capture(hwnd, [area], static () => true, detail)[0];

    internal static bool Unobscured(nint hwnd, Rect area) => Visible(hwnd, [Crop(area, false)]);

    internal static byte[]?[] ReadBatch(nint hwnd, IReadOnlyList<Rect> areas, Func<bool> live,
        DraftImages.Alignment[]? alignment = null) =>
        Capture(hwnd, areas, live, detail: false, pinned: true, alignment: alignment);

    // Never copy a bounding union: the space between two approved rectangles
    // may contain private content. Keep one independent bitmap per crop.
    private static byte[]?[] Capture(nint hwnd, IReadOnlyList<Rect> areas, Func<bool> live, bool detail,
        bool pinned = false, DraftImages.Alignment[]? alignment = null)
    {
        var output = new byte[]?[areas.Count];
        if (areas.Count is 0 or > 8 || alignment != null && alignment.Length != areas.Count || !live()) return output;
        var crops = areas.Select(r => Crop(r, detail)).ToArray();
        if (!Visible(hwnd, crops) || !live()) return output;
        var images = new nint[crops.Length];
        var source = GetDC(0);
        if (source == 0) return output;
        nint dest = 0;
        try
        {
            dest = CreateCompatibleDC(source);
            if (dest == 0) return output;
            Pixel pointer = default;
            bool measured = alignment != null && GetCursorPos(out pointer);
            for (int i = 0; i < crops.Length; i++)
            {
                var r = crops[i];
                if (r.IsEmpty) continue;
                if (!live() || GetForegroundWindow() != hwnd) return output;
                images[i] = CreateCompatibleBitmap(source, r.Width, r.Height);
                var prior = images[i] == 0 ? 0 : SelectObject(dest, images[i]);
                if (prior == 0) { crops[i] = Int32Rect.Empty; continue; }
                if (!BitBlt(dest, 0, 0, r.Width, r.Height, source, r.X, r.Y, 0x00CC0020)) crops[i] = Int32Rect.Empty;
                if (SelectObject(dest, prior) == 0) return output;
            }
            if (!live() || !Visible(hwnd, crops) || !live()) return output;
            for (int i = 0; i < crops.Length; i++)
            {
                if (crops[i].IsEmpty) continue;
                if (!live() || GetForegroundWindow() != hwnd) return new byte[]?[crops.Length];
                var pixels = Imaging.CreateBitmapSourceFromHBitmap(images[i], 0, Int32Rect.Empty,
                    BitmapSizeOptions.FromEmptyOptions());
                if (alignment != null)
                {
                    pixels = Align(pixels, alignment[i]);
                    if (alignment[i].Capture is { } sample)
                    {
                        var r = crops[i];
                        bool Over(Pixel p) => p.X >= r.X && p.X < r.X + r.Width &&
                            p.Y >= r.Y && p.Y < r.Y + r.Height;
                        if (measured && GetCursorPos(out var current) && Over(current) == Over(pointer))
                            sample.Hover = Over(current);
                        sample.Left = r.X;
                    }
                }
                output[i] = Encode(pixels, detail, pinned);
            }
            return live() && GetForegroundWindow() == hwnd ? output : new byte[]?[crops.Length];
        }
        finally
        {
            if (dest != 0) DeleteDC(dest);
            foreach (var image in images) if (image != 0) DeleteObject(image);
            ReleaseDC(0, source);
        }
    }

    // Chromium can round a thumbnail and its UIA bounds in different
    // directions by one physical pixel. Reserve the margin *inside* the
    // approved crop. Compare every RGB byte before lossy JPEG encoding.
    // A moved crop is accepted only for one exact location, never by score.
    internal static BitmapSource Align(BitmapSource pixels, DraftImages.Alignment match)
    {
        var source = new FormatConvertedBitmap(pixels, PixelFormats.Bgr24, null, 0);
        int width = source.PixelWidth - 2, height = source.PixelHeight - 2, stride = width * 3;
        if (match.Sample)
        {
            var rgb = new byte[source.PixelWidth * source.PixelHeight * 3];
            source.CopyPixels(rgb, source.PixelWidth * 3, 0);
            match.Capture = new DraftImages.Raster(source.PixelWidth, source.PixelHeight, rgb);
        }
        var buffer = new byte[stride * height];
        string Digest(Int32Rect rect)
        {
            source.CopyPixels(rect, buffer, stride, 0);
            return $"{width}x{height}/" + Convert.ToHexString(SHA256.HashData(buffer));
        }
        var center = new Int32Rect(1, 1, width, height);
        match.Found = Digest(center);
        if (match.Expected == null || match.Exact) return new CroppedBitmap(source, center);
        Int32Rect? unique = null;
        for (int y = 0; y <= 2; y++)
        for (int x = 0; x <= 2; x++)
        {
            var candidate = new Int32Rect(x, y, width, height);
            if (candidate == center || Digest(candidate) != match.Expected) continue;
            if (unique != null) return new CroppedBitmap(source, center);
            unique = candidate;
        }
        if (unique != null) match.Found = match.Expected;
        return new CroppedBitmap(source, unique ?? center);
    }

    internal static byte[]? Encode(BitmapSource pixels, bool detail = false, bool pinned = false)
    {
        // Even eight high-DPI thumbnails must fit in one frame. Keep the
        // encoding of a tile independent of how many siblings it has, so a
        // new attachment cannot invalidate a cached detail or its action.
        int limit = detail ? 1536 * 1024 : pinned ? 64 * 1024 : 128 * 1024;
        var scale = Math.Min(1.0, (detail ? 2048.0 : 512.0) / Math.Max(pixels.PixelWidth, pixels.PixelHeight));
        if (scale < 1) pixels = new TransformedBitmap(pixels, new ScaleTransform(scale, scale));
        foreach (int quality in detail ? new[] { 96, 87, 75, 57, 40 } : new[] { 90, 78, 65, 48, 32 })
        {
            var encoder = new JpegBitmapEncoder { QualityLevel = quality };
            encoder.Frames.Add(BitmapFrame.Create(pixels));
            using var output = new MemoryStream();
            encoder.Save(output);
            if (output.Length > 0 && output.Length <= limit) return output.ToArray();
        }
        return null;
    }
}
