using System.Runtime.InteropServices;

namespace InputLink;

// One grant covers one local output. A monitor handle, rectangle or DISPLAY number
// alone can be reused after a hot-plug. Never transmit or log the interface name.
internal sealed class DesktopCapture : IDisposable
{
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct MonitorInfo
    {
        public int Size, Left, Top, Right, Bottom, WorkLeft, WorkTop, WorkRight, WorkBottom, Flags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string Device;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DisplayDevice
    {
        public int Size;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string Name;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string Description;
        public uint Flags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string Interface;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string Key;
    }

    [DllImport("user32.dll")] private static extern bool GetMonitorInfoW(nint monitor, ref MonitorInfo info);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern bool EnumDisplayDevicesW(string device, int index, ref DisplayDevice output, uint flags);
    [DllImport("kernel32.dll")] private static extern bool ProcessIdToSessionId(int pid, out int session);
    [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] private static extern nint GetThreadDesktop(uint thread);
    [DllImport("user32.dll")] private static extern bool GetUserObjectInformationW(nint desktop, int index,
        out int value, int size, out int required);
    [DllImport("user32.dll")] private static extern nint GetDC(nint window);
    [DllImport("user32.dll")] private static extern int ReleaseDC(nint window, nint dc);

    private readonly object gate = new();
    private readonly MouseScreen screen;
    private readonly string displayId;
    private readonly int width, height;
    private DesktopCaptureSurface? surface;
    private bool disposed;

    internal DesktopCapture(MouseScreen screen, int width, int height)
        : this(screen, width, height, DisplayId(screen) ?? throw new InvalidOperationException()) { }

    internal DesktopCapture(MouseScreen screen, int width, int height, string displayId)
    {
        DesktopCaptureSurface.CheckSize(width, height);
        ArgumentException.ThrowIfNullOrWhiteSpace(displayId);
        this.screen = screen;
        this.width = width;
        this.height = height;
        this.displayId = displayId;
    }

    internal static bool Available(MouseScreen screen) => DisplayId(screen) != null;

    internal static string? DisplayId(MouseScreen screen)
    {
        if (screen.Handle == 0) return null;
        nint previous = DraftImages.SetThreadDpiAwarenessContext(-4);
        if (previous == 0) return null;
        try { return Inspect(screen); }
        finally { DraftImages.SetThreadDpiAwarenessContext(previous); }
    }

    private static string? Inspect(MouseScreen screen)
    {
        const int inputDesktop = 6; // UOI_IO
        if (!ProcessIdToSessionId(Environment.ProcessId, out int session) || !ShortcutFocus.Unlocked(session) ||
            !GetUserObjectInformationW(GetThreadDesktop(GetCurrentThreadId()), inputDesktop, out int active,
                sizeof(int), out _) || active == 0) return null;

        var info = new MonitorInfo { Size = Marshal.SizeOf<MonitorInfo>() };
        if (!GetMonitorInfoW(screen.Handle, ref info) || string.IsNullOrEmpty(info.Device) ||
            screen.Left != info.Left || screen.Top != info.Top || screen.Width != (long)info.Right - info.Left ||
            screen.Height != (long)info.Bottom - info.Top || screen.Width < 2 || screen.Height < 2) return null;

        // A virtual output without a monitor interface or an ambiguous cloned
        // output cannot establish the identity of a single approved monitor.
        const uint deviceInterface = 1, on = 1, mirroringDriver = 8;
        string? id = null;
        for (int i = 0; i < 64; i++)
        {
            var monitor = new DisplayDevice { Size = Marshal.SizeOf<DisplayDevice>() };
            if (!EnumDisplayDevicesW(info.Device, i, ref monitor, deviceInterface)) return id;
            if ((monitor.Flags & on) == 0) continue;
            if (id != null || (monitor.Flags & mirroringDriver) != 0 ||
                string.IsNullOrWhiteSpace(monitor.Interface)) return null;
            id = monitor.Interface;
        }
        return null;
    }

    private bool Current() => string.Equals(Inspect(screen), displayId, StringComparison.OrdinalIgnoreCase) &&
        NativeEdit.ReadMousePosition()?.Screen == screen;

    // The encoder borrows the returned top-down BGRA until the next Grab or Dispose.
    // Acquire and release the screen DC on the calling thread, even across async ticks.
    internal byte[] Grab()
    {
        lock (gate)
        {
            ObjectDisposedException.ThrowIf(disposed, this);
            try
            {
                nint previous = DraftImages.SetThreadDpiAwarenessContext(-4);
                if (previous == 0) throw new InvalidOperationException();
                try
                {
                    if (!Current()) throw new InvalidOperationException();
                    nint source = GetDC(0);
                    if (source == 0) throw new InvalidOperationException();
                    try
                    {
                        surface ??= new DesktopCaptureSurface(source, width, height);
                        return surface.Copy(source, screen, Current);
                    }
                    finally { ReleaseDC(0, source); }
                }
                finally { DraftImages.SetThreadDpiAwarenessContext(previous); }
            }
            catch
            {
                Dispose();
                throw;
            }
        }
    }

    public void Dispose()
    {
        lock (gate)
        {
            disposed = true;
            surface?.Dispose();
            surface = null;
        }
    }
}
