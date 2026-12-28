using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace InputLink;

// Local cache identity only. Never include an HWND or its owner in a frame.
internal readonly record struct MouseIconSource(nint Handle, int Process, uint Thread)
{
    public override string ToString() => nameof(MouseIconSource);
}

internal readonly record struct MouseBarIcon(int Left, int Top, int Right, int Bottom, byte[] Pixels);

internal static class MouseIcons
{
    internal const int Side = 32, Length = Side * Side * 4;

    // HICONs returned by WM_GETICON and GetClassLongPtr belong to the
    // window. Copy the pixels immediately, without adopting the handle.
    internal static byte[]? FromHandle(nint borrowedHIcon)
    {
        if (borrowedHIcon == 0) return null;
        try
        {
            return Pixels(Imaging.CreateBitmapSourceFromHIcon(borrowedHIcon, Int32Rect.Empty,
                BitmapSizeOptions.FromWidthAndHeight(Side, Side)));
        }
        catch (Exception) { return null; }
    }

    internal static byte[]? Pixels(BitmapSource source)
    {
        if (source.PixelWidth is < 1 or > 2048 || source.PixelHeight is < 1 or > 2048) return null;
        if (source.PixelWidth != Side || source.PixelHeight != Side)
            source = new TransformedBitmap(source,
                new ScaleTransform((double)Side / source.PixelWidth, (double)Side / source.PixelHeight));
        if (source.PixelWidth != Side || source.PixelHeight != Side) return null;
        // Bgra32 is straight alpha. Clear unused colour bytes in fully
        // transparent pixels before converting to the protocol's ARGB order.
        if (source.Format != PixelFormats.Bgra32)
            source = new FormatConvertedBitmap(source, PixelFormats.Bgra32, null, 0);
        var raw = new byte[Length];
        source.CopyPixels(raw, Side * 4, 0);
        bool visible = false;
        for (int i = 0; i < raw.Length; i += 4)
        {
            if (raw[i + 3] == 0) raw.AsSpan(i, 4).Clear();
            else
            {
                visible = true;
                raw.AsSpan(i, 4).Reverse();
            }
        }
        return visible ? raw : null;
    }

    internal static byte[]? FromWindow(nint hwnd) => NativeEdit.WindowIcon(hwnd);
}

internal static partial class NativeEdit
{
    [DllImport("user32.dll")] private static extern nint GetClassLongPtrW(nint window, int index);

    internal static MouseIconSource IconSource(nint window)
    {
        uint thread = GetWindowThreadProcessId(window, out int process);
        return thread == 0 || process == 0 ? default : new(window, process, thread);
    }

    internal static byte[]? WindowIcon(nint window)
    {
        if (window is 0 or 0xffff or -1) return null;
        const uint getIcon = 0x7f;
        // ICON_BIG then ICON_SMALL. One timeout is enough for an unresponsive
        // window; its class icon can still be queried without sending messages.
        foreach (int size in new[] { 1, 0 })
        {
            if (SendMessageTimeoutW(window, getIcon, size, 96, Flags, 25, out var icon) == 0) break;
            if (MouseIcons.FromHandle(icon) is { } pixels) return pixels;
        }
        return MouseIcons.FromHandle(GetClassLongPtrW(window, -14)) ??
            MouseIcons.FromHandle(GetClassLongPtrW(window, -34));
    }

    internal static byte[]? VisibleWindowIcon(MouseIconSource source, Func<bool> live)
    {
        bool Current() => live() && source.Handle != 0 && IconSource(source.Handle) == source &&
            IsWindowVisible(source.Handle) && !IsIconic(source.Handle) &&
            DwmGetWindowAttribute(source.Handle, 14, out int cloaked, sizeof(int)) == 0 && cloaked == 0 &&
            (!GetWindowDisplayAffinity(source.Handle, out uint affinity) || affinity == 0);
        if (!Current()) return null;
        var pixels = MouseIcons.FromWindow(source.Handle);
        // Some native windows expose neither a window nor a class icon.
        // Use only the exact owner's local executable, never a title match.
        if (pixels == null && Current())
        {
            string? path = ProcessPath(source.Process);
            if (Current()) pixels = ExecutableIcon(path);
        }
        return Current() ? pixels : null;
    }
}
