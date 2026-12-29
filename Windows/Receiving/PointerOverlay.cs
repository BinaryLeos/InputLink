using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Threading;

namespace InputLink;

internal readonly record struct PointerPlacement(int Left, int Top, int Side, bool FlipX, bool FlipY)
{
    internal static PointerPlacement At(MousePosition point, PointerSettings style, uint dpi)
    {
        // All native coordinates include the monitor origin, which may be negative.
        int side = 2 * (int)Math.Round(style.Size * (dpi / 192.0));
        int tip = (int)Math.Round(side * PointerGlyph.Tip / PointerGlyph.GridSize);
        bool arrow = style.Shape == PointerShape.Arrow;
        bool x = arrow && point.X + side - tip > point.Screen.Width;
        bool y = arrow && point.Y + side - tip > point.Screen.Height;
        int Offset(bool flip) => !arrow ? side / 2 : flip ? side - tip : tip;
        return new(point.Screen.Left + point.X - Offset(x), point.Screen.Top + point.Y - Offset(y), side, x, y);
    }
}

// One per authenticated receiver connection. The worker publishes only actual positions.
// The dispatcher owns the overlay and never waits on the mouse lock.
internal sealed class PointerOverlay(Func<PointerSettings> settings) : IDisposable
{
    private const int HoldMs = 2300;
    private const double RestingOpacity = .78;
    private readonly Dispatcher ui = Dispatcher.CurrentDispatcher;
    private readonly object gate = new();
    private bool pending, disposed;
    private bool? remote;
    private MousePosition? latest;
    private long lastUpdate;
    private DispatcherTimer? timer;
    private HwndSource? surface;
    private MouseScreen? monitor;
    private PointerGlyph? glyph;
    private bool shown, resting;
    internal nint Handle => surface?.Handle ?? 0;

    internal static bool Enabled(PointerMode mode, bool remote) =>
        mode == PointerMode.Always || mode == PointerMode.Auto && remote;

    // The same logon session can move between a physical console and RDP.
    internal void SessionChanged() => ui.InvokeAsync(() =>
    {
        remote = null;
        Hide();
    });

    private bool IsRemote() => remote ??= ShortcutFocus.RdpSession() ?? GetSystemMetrics(RemoteSession) != 0;

    internal void Post(MousePosition? position)
    {
        lock (gate)
        {
            if (disposed) return;
            latest = position;
            lastUpdate = Environment.TickCount64;
            if (pending) return;
            pending = true;
        }
        ui.InvokeAsync(Render, DispatcherPriority.Render);
    }

    private void Render()
    {
        MousePosition? sample;
        long age;
        lock (gate)
        {
            pending = false;
            if (disposed) return;
            sample = latest;
            age = Environment.TickCount64 - lastUpdate;
        }
        var style = settings();
        if (sample is not { } point || age >= HoldMs ||
            !Enabled(style.Mode, style.Mode == PointerMode.Auto && IsRemote()))
        {
            Hide();
            return;
        }

        // The WPF application can be system-DPI aware. Place this one native surface
        // in the same physical coordinate space as ReadMousePosition and PositionMouse.
        nint previous = DraftImages.SetThreadDpiAwarenessContext(-4);
        if (previous == 0) { Hide(); return; }
        try
        {
            if (monitor != point.Screen || surface == null) Create(point.Screen);
            var placement = PointerPlacement.At(point, style, GetDpiForWindow(Handle));
            glyph!.Appearance = style;
            glyph.Orient(placement.FlipX, placement.FlipY);
            if (resting)
            {
                glyph.BeginAnimation(UIElement.OpacityProperty, null);
                glyph.Opacity = 1;
                resting = false;
            }
            if (!SetWindowPos(Handle, -1, placement.Left, placement.Top, placement.Side, placement.Side,
                NoActivate | NoOwnerZOrder | Show))
            {
                CloseSurface();
                return;
            }
            shown = true;
            // Only arrows fade on idle. The ring keeps its chosen transparency and solid hotspot.
            if (style.Shape == PointerShape.Ring)
            {
                timer?.Stop();
                return;
            }
            if (timer == null)
            {
                timer = new DispatcherTimer(DispatcherPriority.Background, ui);
                timer.Tick += OnTimer;
            }
            if (!timer.IsEnabled) Schedule(HoldMs - age);
        }
        catch (Exception ex) when (ex is Win32Exception or InvalidOperationException or COMException)
        {
            // Losing a display or a window during RDP reconnect must not stop input.
            CloseSurface();
        }
        finally { DraftImages.SetThreadDpiAwarenessContext(previous); }
    }

    private void Create(MouseScreen screen)
    {
        CloseSurface();
        // Disabled as well as transparent. In particular WindowFromPoint must still
        // identify the underlying application for the normal click permission check.
        surface = new HwndSource(new HwndSourceParameters("InputLink Pointer", 1, 1)
        {
            PositionX = screen.Left, PositionY = screen.Top,
            WindowStyle = Popup | Disabled,
            ExtendedWindowStyle = Transparent | ToolWindow | NoActivateStyle | Topmost,
            UsesPerPixelOpacity = true
        });
        surface.SizeToContent = SizeToContent.Manual;
        surface.CompositionTarget.BackgroundColor = Colors.Transparent;
        glyph = new PointerGlyph { IsHitTestVisible = false, Focusable = false };
        surface.RootVisual = glyph;
        monitor = screen;
    }

    private void Schedule(long delay)
    {
        timer!.Interval = TimeSpan.FromMilliseconds(Math.Max(1, delay));
        timer.Start();
    }

    private void OnTimer(object? sender, EventArgs args)
    {
        timer!.Stop();
        if (!shown || glyph == null || glyph.Appearance.Shape != PointerShape.Arrow) return;
        long elapsed;
        lock (gate) elapsed = Environment.TickCount64 - lastUpdate;
        if (elapsed < HoldMs) Schedule(HoldMs - elapsed);
        else
        {
            // Keep a precise aim point while the user decides where to click.
            resting = true;
            glyph.Opacity = RestingOpacity;
            if (SystemParameters.ClientAreaAnimation)
                glyph.BeginAnimation(UIElement.OpacityProperty,
                    new DoubleAnimation(1, RestingOpacity, TimeSpan.FromMilliseconds(200)));
        }
    }

    private void Hide()
    {
        timer?.Stop();
        if (shown && Handle != 0) ShowWindow(Handle, 0);
        shown = false;
    }

    private void CloseSurface()
    {
        Hide();
        surface?.Dispose();
        surface = null;
        glyph = null;
        monitor = null;
        resting = false;
    }

    public void Dispose()
    {
        lock (gate) disposed = true;
        CloseSurface();
    }

    private const int RemoteSession = 0x1000;
    private const int Popup = unchecked((int)0x80000000), Disabled = 0x08000000;
    private const int NoActivateStyle = 0x08000000, ToolWindow = 0x80, Transparent = 0x20, Topmost = 8;
    private const uint NoActivate = 0x10, Show = 0x40, NoOwnerZOrder = 0x200;

    [DllImport("user32.dll")] private static extern int GetSystemMetrics(int metric);
    [DllImport("user32.dll")] private static extern uint GetDpiForWindow(nint window);
    [DllImport("user32.dll")] private static extern bool ShowWindow(nint window, int command);
    [DllImport("user32.dll")] private static extern bool SetWindowPos(nint window, nint after, int x, int y,
        int width, int height, uint flags);
}
