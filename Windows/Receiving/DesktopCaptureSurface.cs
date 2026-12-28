using System.Runtime.InteropServices;

namespace InputLink;

// Keep one low-resolution, top-down DIB for the entire stream. The source can
// also be an in-memory DC so checks exercise GDI without accessing any desktop.
internal sealed class DesktopCaptureSurface : IDisposable
{
    [StructLayout(LayoutKind.Sequential)]
    private struct BitmapHeader
    {
        public int Size, Width, Height;
        public ushort Planes, BitCount;
        public int Compression, ImageSize, XPixelsPerMetre, YPixelsPerMetre, ColoursUsed, ImportantColours;
    }

    [DllImport("gdi32.dll")] private static extern nint CreateCompatibleDC(nint source);
    [DllImport("gdi32.dll")] private static extern bool DeleteDC(nint dc);
    [DllImport("gdi32.dll")] private static extern nint CreateDIBSection(nint dc, ref BitmapHeader info,
        uint usage, out nint pixels, nint section, uint offset);
    [DllImport("gdi32.dll")] private static extern nint SelectObject(nint dc, nint image);
    [DllImport("gdi32.dll")] private static extern bool DeleteObject(nint image);
    [DllImport("gdi32.dll")] private static extern int SetStretchBltMode(nint dc, int mode);
    [DllImport("gdi32.dll")] private static extern bool SetBrushOrgEx(nint dc, int x, int y, nint previous);
    [DllImport("gdi32.dll")] private static extern bool PatBlt(nint dc, int x, int y, int w, int h, uint op);
    [DllImport("gdi32.dll")] private static extern bool StretchBlt(nint dest, int x, int y, int w, int h,
        nint source, int sx, int sy, int sw, int sh, uint op);
    [DllImport("gdi32.dll")] private static extern bool GdiFlush();

    private readonly int width, height;
    private readonly byte[] bytes;
    private readonly nint image, previous, pixels;
    internal nint DC { get; private set; }

    internal static void CheckSize(int width, int height)
    {
        if (width is < 2 or > 960 || width % 2 != 0) throw new ArgumentOutOfRangeException(nameof(width));
        if (height is < 2 or > 960 || height % 2 != 0) throw new ArgumentOutOfRangeException(nameof(height));
    }

    internal DesktopCaptureSurface(nint source, int width, int height)
    {
        CheckSize(width, height);
        this.width = width;
        this.height = height;
        bytes = new byte[width * height * 4];
        var info = new BitmapHeader
        {
            Size = Marshal.SizeOf<BitmapHeader>(), Width = width, Height = -height, Planes = 1, BitCount = 32
        };
        DC = CreateCompatibleDC(source);
        if (DC == 0) throw new InvalidOperationException();
        try
        {
            image = CreateDIBSection(DC, ref info, 0, out pixels, 0, 0);
            if (image == 0 || pixels == 0) throw new InvalidOperationException();
            previous = SelectObject(DC, image);
            const int halftone = 4;
            if (previous is 0 or -1 || SetStretchBltMode(DC, halftone) == 0 ||
                !SetBrushOrgEx(DC, 0, 0, 0)) throw new InvalidOperationException();
        }
        catch
        {
            Dispose();
            throw;
        }
    }

    internal byte[] Copy(nint source, MouseScreen area, Func<bool> stillAllowed)
    {
        ObjectDisposedException.ThrowIf(DC == 0, this);
        // Clear any pixels left uncovered by clipping. Include layered windows,
        // leaving the separate mouse cursor to the client's position overlay.
        const uint black = 0x00000042, sourceCopy = 0x00CC0020, captureBlt = 0x40000000;
        bool copied = source != 0 && PatBlt(DC, 0, 0, width, height, black) &&
            StretchBlt(DC, 0, 0, width, height, source, area.Left, area.Top, area.Width, area.Height,
                sourceCopy | captureBlt);
        if (!GdiFlush() || !copied || !stillAllowed())
        {
            Array.Clear(bytes);
            throw new InvalidOperationException();
        }
        Marshal.Copy(pixels, bytes, 0, bytes.Length);
        // BI_RGB leaves the high byte unspecified. Always supply opaque BGRA.
        for (int i = 3; i < bytes.Length; i += 4) bytes[i] = 255;
        return bytes;
    }

    public void Dispose()
    {
        if (DC == 0) return;
        if (previous is not (0 or -1)) SelectObject(DC, previous);
        DeleteDC(DC);
        if (image != 0) DeleteObject(image);
        DC = 0;
        Array.Clear(bytes);
    }
}
