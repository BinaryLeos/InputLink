using System.Runtime.InteropServices;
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

    private static bool Visible(nint hwnd, int x, int y, int w, int h)
    {
        var origin = new Pixel(0, 0);
        if (hwnd == 0 || GetForegroundWindow() != hwnd || !IsWindowVisible(hwnd) || IsIconic(hwnd) ||
            !GetClientRect(hwnd, out var client) || !ClientToScreen(hwnd, ref origin) ||
            x < origin.X || y < origin.Y || x + w > origin.X + client.Right || y + h > origin.Y + client.Bottom ||
            GetWindowDisplayAffinity(hwnd, out uint affinity) && affinity != 0) return false;

        // Check every higher top-level window, even a transparent, non-activating
        // overlay which would not be returned by WindowFromPoint.
        int budget = 256;
        for (nint above = GetWindow(hwnd, 3); above != 0; above = GetWindow(above, 3))
        {
            if (--budget == 0) return false;
            if (!IsWindowVisible(above) || IsIconic(above)) continue;
            if (!GetWindowRect(above, out var other)) return false;
            if (other.Left >= x + w || other.Right <= x || other.Top >= y + h || other.Bottom <= y) continue;
            if (DwmGetWindowAttribute(above, 14, out int cloaked, 4) != 0 || cloaked == 0) return false;
        }

        nint monitor = MonitorFromPoint(new Pixel(x, y), 0);
        bool Inside(int px, int py)
        {
            var p = new Pixel(px, py);
            return monitor != 0 && MonitorFromPoint(p, 0) == monitor && GetAncestor(WindowFromPoint(p), 2) == hwnd;
        }
        return Inside(x, y) && Inside(x + w - 1, y) && Inside(x, y + h - 1) &&
            Inside(x + w - 1, y + h - 1) && Inside(x + w / 2, y + h / 2) && GetForegroundWindow() == hwnd;
    }

    internal static byte[]? Read(nint hwnd, Rect area, bool detail = false)
    {
        int edge = detail ? 5120 : 2048;
        if (area.IsEmpty || area.Width < 12 || area.Width > edge || area.Height < 12 || area.Height > edge ||
            area.Width * area.Height > 13_000_000 ||
            !(Math.Abs(area.X) < 1000000 && Math.Abs(area.Y) < 1000000)) return null;
        int x = (int)Math.Ceiling(area.Left), y = (int)Math.Ceiling(area.Top);
        int w = (int)Math.Floor(area.Right) - x, h = (int)Math.Floor(area.Bottom) - y;
        if (!Visible(hwnd, x, y, w, h)) return null;
        var source = GetDC(0);
        if (source == 0) return null;
        nint dest = 0, image = 0, prior = 0;
        try
        {
            dest = CreateCompatibleDC(source);
            image = CreateCompatibleBitmap(source, w, h);
            if (dest == 0 || image == 0 || (prior = SelectObject(dest, image)) == 0) return null;
            if (GetForegroundWindow() != hwnd ||
                !BitBlt(dest, 0, 0, w, h, source, x, y, 0x00CC0020) || !Visible(hwnd, x, y, w, h)) return null;
            SelectObject(dest, prior);
            prior = 0;
            var pixels = Imaging.CreateBitmapSourceFromHBitmap(image, 0, Int32Rect.Empty,
                BitmapSizeOptions.FromEmptyOptions());
            return Encode(pixels, detail);
        }
        finally
        {
            if (prior != 0) SelectObject(dest, prior);
            if (image != 0) DeleteObject(image);
            if (dest != 0) DeleteDC(dest);
            ReleaseDC(0, source);
        }
    }

    internal static byte[]? Encode(BitmapSource pixels, bool detail = false)
    {
        var scale = Math.Min(1.0, (detail ? 2048.0 : 512.0) / Math.Max(pixels.PixelWidth, pixels.PixelHeight));
        if (scale < 1) pixels = new TransformedBitmap(pixels, new ScaleTransform(scale, scale));
        foreach (int quality in detail ? new[] { 96, 87, 75, 57, 40 } : new[] { 90, 70, 48 })
        {
            var encoder = new JpegBitmapEncoder { QualityLevel = quality };
            encoder.Frames.Add(BitmapFrame.Create(pixels));
            using var output = new MemoryStream();
            encoder.Save(output);
            if (output.Length > 0 && output.Length <= (detail ? 1536 * 1024 : 131072)) return output.ToArray();
        }
        return null;
    }
}
