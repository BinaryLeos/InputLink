using System.Drawing;
using System.Windows.Automation;
using Rect = System.Windows.Rect;

namespace InputLink;

// Called only on the dedicated shell MTA. Button identities are local to this
// pass: neither an AutomationElement nor an AppID goes into the icon cache.
internal static class MouseTaskbar
{
    internal static MouseBarIcon[] Read(MouseScreen screen, MouseWindow bar, nint handle, Func<bool> live)
    {
        if (bar.Kind != "bar" || handle == 0 || !live()) return [];
        nint previous = DraftImages.SetThreadDpiAwarenessContext(-4);
        if (previous == 0) return [];
        try
        {
            bool Valid() => live() && NativeEdit.IsTaskbar(handle);
            if (!Valid()) return [];
            var ids = Buttons(screen, bar, handle, live).Select(b => b.Id)
                .ToHashSet(StringComparer.OrdinalIgnoreCase);
            if (ids.Count == 0 || !Valid()) return [];
            var icons = new Dictionary<string, byte[]>(StringComparer.OrdinalIgnoreCase);
            foreach (string id in ids)
            {
                if (!live()) return [];
                if (!LocalExecutable(id) && NativeEdit.RegisteredIcon(id) is { } pixels) icons[id] = pixels;
            }
            ids.ExceptWith(icons.Keys);
            if (ids.Count != 0) NativeEdit.MatchTaskbarIcons(ids, icons, live);
            foreach (string id in ids)
            {
                if (!live()) return [];
                if (LocalExecutable(id) && NativeEdit.ExecutableIcon(id) is { } pixels) icons[id] = pixels;
            }
            if (!Valid() || icons.Count == 0) return [];
            // First use of the shell namespace can take seconds. Reacquire
            // the actual buttons, including their current order and bounds.
            var result = new List<MouseBarIcon>();
            foreach (var (id, bounds) in Buttons(screen, bar, handle, live))
            {
                if (!live()) return [];
                if (!icons.TryGetValue(id, out var icon)) continue;
                var point = new Point(screen.Left + bounds.Left + bounds.Width / 2,
                    screen.Top + bounds.Top + bounds.Height / 2);
                if (NativeEdit.TaskbarHit(handle, point))
                    result.Add(new(bounds.Left, bounds.Top, bounds.Right, bounds.Bottom, icon));
            }
            return Valid() ? result.ToArray() : [];
        }
        finally { DraftImages.SetThreadDpiAwarenessContext(previous); }
    }

    // Do not query Name, HelpText or descendants of other applications.
    // Start, search, widgets, notification icons and overflow are not apps.
    private static IEnumerable<(string Id, Rectangle Bounds)> Buttons(
        MouseScreen screen, MouseWindow bar, nint handle, Func<bool> live)
    {
        var root = AutomationElement.FromHandle(handle);
        if (!live()) yield break;
        var request = new CacheRequest { AutomationElementMode = AutomationElementMode.None };
        request.Add(AutomationElement.AutomationIdProperty);
        request.Add(AutomationElement.BoundingRectangleProperty);
        request.Add(AutomationElement.IsOffscreenProperty);
        AutomationElementCollection buttons;
        using (request.Activate())
            buttons = root.FindAll(TreeScope.Descendants, new AndCondition(
                new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Button),
                new PropertyCondition(AutomationElement.ClassNameProperty, "Taskbar.TaskListButtonAutomationPeer")));
        var seen = new HashSet<Rectangle>();
        foreach (AutomationElement button in buttons)
        {
            if (!live() || seen.Count == 64) yield break;
            var data = button.Cached;
            if (!data.IsOffscreen && AppId(data.AutomationId) is { } id &&
                Clip(screen, bar, data.BoundingRectangle) is { } bounds && seen.Add(bounds))
                yield return (id, bounds);
        }
    }

    internal static bool LocalExecutable(string id) => id.Length > 7 && char.IsAsciiLetter(id[0]) &&
        id[1] == ':' && id[2] == '\\' && !id.AsSpan(2).Contains(':') &&
        id.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) && !id.Contains("..") &&
        !id.Contains('/') && !id.Contains(@"\.\") && !id.Contains(@"\\");

    // Some desktop AppIDs have a final ".app.<program>" component but
    // neither a registered shortcut nor a per-window property. Only match
    // the entire component, and require one unambiguous executable below.
    internal static string? ProgramName(string id)
    {
        int at = id.LastIndexOf(".app.", StringComparison.OrdinalIgnoreCase);
        return at > 0 && id.Length >= at + 8 && !LocalExecutable(id) ? id[(at + 5)..] : null;
    }

    internal static string? AppId(string? value)
    {
        if (value == null || !value.StartsWith("Appid:", StringComparison.OrdinalIgnoreCase)) return null;
        string id = value[6..].Trim();
        if (id.Length is < 1 or > 512 || id.Any(char.IsControl) || id.Contains("..") ||
            id.IndexOfAny(['/', '*', '?', '"', '|', '<', '>']) >= 0) return null;
        return LocalExecutable(id) || id.IndexOfAny([':', '\\']) < 0 ? id : null;
    }

    internal static Rectangle? Clip(MouseScreen screen, MouseWindow bar, Rect bounds)
    {
        if (bounds.IsEmpty || bounds.Width < 1 || bounds.Height < 1 || !double.IsFinite(bounds.Left) ||
            !double.IsFinite(bounds.Top) || !double.IsFinite(bounds.Right) || !double.IsFinite(bounds.Bottom)) return null;
        int X(double x) => (int)Math.Clamp(Math.Round(x - screen.Left), bar.Left, bar.Right);
        int Y(double y) => (int)Math.Clamp(Math.Round(y - screen.Top), bar.Top, bar.Bottom);
        var box = Rectangle.FromLTRB(X(bounds.Left), Y(bounds.Top), X(bounds.Right), Y(bounds.Bottom));
        return box.Width > 0 && box.Height > 0 && box.Width >= bounds.Width / 2 &&
            box.Height >= bounds.Height / 2 ? box : null;
    }
}
