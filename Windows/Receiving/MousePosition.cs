using System.Drawing;
using System.Runtime.InteropServices;

namespace InputLink;

// Only width, height and monitor-relative coordinates leave this process.
internal readonly record struct MouseScreen(nint Handle, int Left, int Top, int Width, int Height)
{
    internal Point? PointAt(int x, int y) => x >= 0 && x < Width && y >= 0 && y < Height
        ? new Point(Left + x, Top + y) : null;
}

internal readonly record struct MousePosition(MouseScreen Screen, int X, int Y)
{
    internal static MousePosition? FromDesktop(nint monitor, int left, int top, int right, int bottom, Point cursor)
    {
        long width = (long)right - left, height = (long)bottom - top;
        if (monitor == 0 || width is < 2 or > 131072 || height is < 2 or > 131072 ||
            cursor.X < left || cursor.X >= right || cursor.Y < top || cursor.Y >= bottom) return null;
        return new(new MouseScreen(monitor, left, top, (int)width, (int)height), cursor.X - left, cursor.Y - top);
    }
}

internal static partial class NativeEdit
{
    [StructLayout(LayoutKind.Sequential)]
    private struct MonitorInfo
    {
        public int Size, Left, Top, Right, Bottom, WorkLeft, WorkTop, WorkRight, WorkBottom, Flags;
    }

    [DllImport("user32.dll")] private static extern nint MonitorFromPoint(Point point, uint flags);
    [DllImport("user32.dll")] private static extern nint MonitorFromWindow(nint window, uint flags);
    [DllImport("user32.dll")] private static extern bool GetMonitorInfoW(nint monitor, ref MonitorInfo info);
    [DllImport("user32.dll")] private static extern bool SetCursorPos(int x, int y);

    // The receiver explicitly authorizes the display containing its own window.
    internal static MouseScreen? WindowScreen(nint window)
    {
        nint previous = DraftImages.SetThreadDpiAwarenessContext(-4);
        if (previous == 0) return null;
        try
        {
            nint monitor = MonitorFromWindow(window, 0);
            var info = new MonitorInfo { Size = Marshal.SizeOf<MonitorInfo>() };
            if (monitor == 0 || !GetMonitorInfoW(monitor, ref info)) return null;
            return MousePosition.FromDesktop(monitor, info.Left, info.Top, info.Right, info.Bottom,
                new Point(info.Left, info.Top))?.Screen;
        }
        finally { DraftImages.SetThreadDpiAwarenessContext(previous); }
    }

    // Use the whole monitor, including the taskbar. Read and write in the
    // same per-monitor DPI context, even on a mixed-scale virtual desktop.
    private static MousePosition? ReadCursor()
    {
        if (!GetCursorPos(out var point)) return null;
        var monitor = MonitorFromPoint(point, 0);
        var bounds = new MonitorInfo { Size = Marshal.SizeOf<MonitorInfo>() };
        return monitor != 0 && GetMonitorInfoW(monitor, ref bounds)
            ? MousePosition.FromDesktop(monitor, bounds.Left, bounds.Top, bounds.Right, bounds.Bottom, point)
            : null;
    }

    internal static MousePosition? ReadMousePosition()
    {
        nint previous = DraftImages.SetThreadDpiAwarenessContext(-4);
        if (previous == 0) return null;
        try { return ReadCursor(); }
        finally { DraftImages.SetThreadDpiAwarenessContext(previous); }
    }

    internal static bool ButtonsFree(Func<int, bool> down) =>
        !down(1) && !down(2) && !down(4) && !down(5) && !down(6);

    internal static bool PositionMouse(MouseScreen screen, Point point)
    {
        nint previous = DraftImages.SetThreadDpiAwarenessContext(-4);
        if (previous == 0) return false;
        try
        {
            // Do not turn a jump into a drag, including with a physical
            // mouse. An unplugged or reconfigured monitor cancels the jump.
            return ReadCursor()?.Screen == screen && ButtonsFree(Down) && SetCursorPos(point.X, point.Y);
        }
        finally { DraftImages.SetThreadDpiAwarenessContext(previous); }
    }
}
