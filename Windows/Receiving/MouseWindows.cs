using System.Drawing;
using System.Runtime.InteropServices;
using System.Text.Json.Serialization;

namespace InputLink;

internal readonly record struct MouseBarItem(
    [property: JsonPropertyName("left")] int Left,
    [property: JsonPropertyName("top")] int Top,
    [property: JsonPropertyName("right")] int Right,
    [property: JsonPropertyName("bottom")] int Bottom,
    [property: JsonPropertyName("icon")] string Icon);

internal readonly record struct MouseWindow(
    [property: JsonPropertyName("kind")] string Kind,
    [property: JsonPropertyName("left")] int Left,
    [property: JsonPropertyName("top")] int Top,
    [property: JsonPropertyName("right")] int Right,
    [property: JsonPropertyName("bottom")] int Bottom)
{
    [JsonIgnore] internal MouseIconSource Source { get; init; }
    [JsonPropertyName("icon"), JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Icon { get; init; }
    [JsonPropertyName("items"), JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public MouseBarItem[]? Items { get; init; }

    internal static readonly IEqualityComparer<MouseWindow> DrawingComparer = EqualityComparer<MouseWindow>.Create(
        (a, b) => (a with { Items = null }) == (b with { Items = null }) && a.Items.AsSpan().SequenceEqual(b.Items),
        row => (row with { Items = null }).GetHashCode());
}

internal sealed class MouseLayout(MouseScreen screen)
{
    private readonly List<MouseWindow> windows = [];
    private readonly List<Rectangle> open = [new(0, 0, screen.Width, screen.Height)];
    internal bool Complete => open.Count == 0 || windows.Count == 128;

    // Visit from front to back. Subtract the union of higher rectangles,
    // keeping the clipped outline only when some part remains exposed.
    internal void Add(string kind, int left, int top, int right, int bottom, Func<Point, bool>? hitBar = null,
        nint iconWindow = 0)
    {
        if (Complete) return;
        int X(int x) => (int)Math.Clamp((long)x - screen.Left, 0, screen.Width);
        int Y(int y) => (int)Math.Clamp((long)y - screen.Top, 0, screen.Height);
        var area = Rectangle.FromLTRB(X(left), Y(top), X(right), Y(bottom));
        if (area.Width <= 0 || area.Height <= 0) return;
        if (kind == "bar")
        {
            // Ignore an auto-hidden reveal strip, including an adjacent
            // monitor's offscreen taskbar. Verify exposed shell hit targets.
            bool horizontal = area.Width >= area.Height;
            if (horizontal ? area.Height <= 3 || area.Width < screen.Width / 2 ||
                    area.Top > 3 && area.Bottom < screen.Height - 3
                : area.Width <= 3 || area.Height < screen.Height / 2 ||
                    area.Left > 3 && area.Right < screen.Width - 3) return;
            if (hitBar != null && !open.Any(part =>
            {
                var visible = Rectangle.Intersect(part, area);
                if (visible.Width <= 0 || visible.Height <= 0) return false;
                bool Hit(int quarter) => hitBar(new Point(
                    screen.Left + visible.Left + visible.Width * (horizontal ? quarter : 2) / 4,
                    screen.Top + visible.Top + visible.Height * (horizontal ? 2 : quarter) / 4));
                return Hit(2) || Hit(1) || Hit(3);
            })) return;
        }

        bool found = false;
        for (int index = open.Count - 1; index >= 0; index--)
        {
            var part = open[index];
            var overlap = Rectangle.Intersect(part, area);
            if (overlap.Width <= 0 || overlap.Height <= 0) continue;
            found = true;
            open[index] = open[^1];
            open.RemoveAt(open.Count - 1);
            void Keep(int l, int t, int r, int b)
            {
                if (l < r && t < b) open.Add(Rectangle.FromLTRB(l, t, r, b));
            }
            Keep(part.Left, part.Top, part.Right, overlap.Top);
            Keep(part.Left, overlap.Bottom, part.Right, part.Bottom);
            Keep(part.Left, overlap.Top, overlap.Left, overlap.Bottom);
            Keep(overlap.Right, overlap.Top, part.Right, overlap.Bottom);
        }
        if (found) windows.Add(new(kind, area.Left, area.Top, area.Right, area.Bottom)
            { Source = iconWindow == 0 ? default : NativeEdit.IconSource(iconWindow) });
    }

    internal MouseWindow[] BackToFront() => windows.AsEnumerable().Reverse().ToArray();
}

internal static partial class NativeEdit
{
    [StructLayout(LayoutKind.Sequential)]
    private struct WindowRect { public int Left, Top, Right, Bottom; }

    [DllImport("user32.dll")] private static extern nint GetTopWindow(nint parent);
    [DllImport("user32.dll")] private static extern nint GetWindow(nint handle, uint which);
    [DllImport("user32.dll")] private static extern bool GetWindowRect(nint handle, out WindowRect rectangle);
    [DllImport("user32.dll")] private static extern bool IsIconic(nint handle);
    [DllImport("user32.dll")] private static extern bool GetWindowDisplayAffinity(nint handle, out uint affinity);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern nint FindWindowExW(nint parent, nint after, string className, nint title);
    [DllImport("user32.dll")]
    private static extern bool GetLayeredWindowAttributes(nint window, out uint color, out byte alpha, out uint flags);
    [DllImport("dwmapi.dll")]
    private static extern int DwmGetWindowAttribute(nint window, int key, out int value, int size);
    [DllImport("dwmapi.dll")]
    private static extern int DwmGetWindowAttribute(nint window, int key, out WindowRect value, int size);

    // Match fixed shell classes locally. A null title filter avoids reading
    // window captions. Do not identify arbitrary apps or enumerate processes.
    private static HashSet<nint> ShellWindows(params string[] classes)
    {
        var result = new HashSet<nint>();
        foreach (string name in classes)
        {
            nint handle = 0;
            while ((handle = FindWindowExW(0, handle, name, 0)) != 0)
                if (!result.Add(handle) || result.Count >= 256) break;
        }
        return result;
    }

    internal static bool LayoutEligible(bool visible, bool minimized, int extended, bool bar)
    {
        const int transparent = 0x20, toolWindow = 0x80, noActivate = 0x08000000;
        return visible && !minimized &&
            (bar || (extended & (transparent | toolWindow | noActivate)) == 0);
    }

    internal static MouseWindow[]? ReadMouseWindows(MouseScreen screen, nint foreground, Func<bool> live,
        bool icons = false)
    {
        const int frameBounds = 9, cloaked = 14, layered = 0x80000;
        bool Valid() => live() && GetForegroundWindow() == foreground && ReadCursor()?.Screen == screen;
        nint previous = DraftImages.SetThreadDpiAwarenessContext(-4);
        if (previous == 0) return null;
        try
        {
            if (!Valid()) return null;
            var bars = ShellWindows("Shell_TrayWnd", "Shell_SecondaryTrayWnd");
            var ignored = ShellWindows("Progman", "WorkerW", "tooltips_class32", "#32768",
                "TaskListThumbnailWnd", "NotifyIconOverflowWindow", "TopLevelWindowForOverflowXamlIsland");
            var layout = new MouseLayout(screen);
            var seen = new HashSet<nint>();
            // GetTopWindow + GW_HWNDNEXT preserves shell and fullscreen Z order.
            // Discard an inconsistent pass if windows change during enumeration.
            for (nint window = GetTopWindow(0); window != 0 && !layout.Complete; window = GetWindow(window, 2))
            {
                if (!live() || !seen.Add(window) || seen.Count > 8192) return null;
                bool bar = bars.Contains(window);
                int extended = GetWindowLongW(window, -20);
                if (ignored.Contains(window) || !LayoutEligible(IsWindowVisible(window), IsIconic(window), extended, bar) ||
                    DwmGetWindowAttribute(window, cloaked, out int hidden, sizeof(int)) != 0 || hidden != 0 ||
                    GetWindowDisplayAffinity(window, out uint affinity) && affinity != 0 ||
                    (extended & layered) != 0 && GetLayeredWindowAttributes(window, out _, out byte alpha, out uint flags)
                        && (flags & 2) != 0 && alpha == 0) continue;
                // DWM excludes the invisible resize frame. A taskbar uses its
                // actual moving rectangle, not a fixed work-area reservation.
                WindowRect bounds;
                if ((bar || DwmGetWindowAttribute(window, frameBounds, out bounds, Marshal.SizeOf<WindowRect>()) != 0) &&
                    !GetWindowRect(window, out bounds)) continue;
                layout.Add(bar ? "bar" : window == foreground ? "active" : "window",
                    bounds.Left, bounds.Top, bounds.Right, bounds.Bottom,
                    bar ? point => GetAncestor(WindowFromPoint(point), 2) == window : null, icons ? window : 0);
            }
            return Valid() ? layout.BackToFront() : null;
        }
        finally { DraftImages.SetThreadDpiAwarenessContext(previous); }
    }
}
