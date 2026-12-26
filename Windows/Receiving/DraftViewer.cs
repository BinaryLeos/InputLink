using System.Windows;
using System.Windows.Automation;
using System.Diagnostics;
using System.Runtime.InteropServices;

namespace InputLink;

// The only accepted Chromium actions are the preview trigger and the
// per-image remove control from the revalidated composer. No screen clicks.
internal static class DraftViewer
{
    [DllImport("user32.dll")] private static extern nint GetForegroundWindow();

    internal static bool CanOpen(AutomationElement button) =>
        button.TryGetCurrentPattern(ExpandCollapsePattern.Pattern, out var raw) &&
        ((ExpandCollapsePattern)raw).Current.ExpandCollapseState == ExpandCollapseState.Collapsed;

    private static bool Same(AutomationElement? first, AutomationElement second) =>
        first != null && AutomationElement.Equals(first, second);

    private static bool Active(AutomationElement dialog, nint window) =>
        GetForegroundWindow() == window && Same(AutomationElement.FocusedElement, dialog) &&
        dialog.Current is { IsEnabled: true, IsOffscreen: false };

    internal static bool CloseLabel(string label) =>
        label.Trim().ToLowerInvariant() is "关闭查看器" or "关闭图片查看器" or "close viewer" or "close image viewer";

    private static AutomationElement[] Children(AutomationElement scope, ControlType type) =>
        scope.FindAll(TreeScope.Descendants, new PropertyCondition(AutomationElement.ControlTypeProperty, type))
            .Cast<AutomationElement>().Where(e => !e.Current.IsOffscreen && e.Current.ProcessId == scope.Current.ProcessId)
            .ToArray();

    // Chrome rebuilds the accessibility subtree as a modal opens and closes.
    // Recover only from the same focused thumbnail in its original composer.
    private static void Restore(nint window, int pid, Rect original, Rect tile, Func<bool> live)
    {
        var walker = TreeWalker.RawViewWalker;
        // The modal disappears before the viewer finishes restoring its
        // trigger. Focusing the editor earlier is undone by Chromium.
        Thread.Sleep(260);
        for (int i = 0; i < 16 && GetForegroundWindow() == window && live(); i++)
        {
            Thread.Sleep(45);
            var focus = AutomationElement.FocusedElement;
            if (focus == null || focus.Current.ProcessId != pid) return;
            if (focus.Current.ControlType == ControlType.Window) continue;
            if (focus.Current.ControlType != ControlType.Button || focus.Current.BoundingRectangle != tile) return;
            var container = walker.GetParent(focus);
            var panel = container == null ? null : walker.GetParent(container);
            if (panel == null || panel.Current.ControlType == ControlType.Document) return;
            var edits = panel.FindAll(TreeScope.Children,
                new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Edit));
            if (edits.Count != 1 || edits[0].Current.BoundingRectangle != original ||
                !PinnedBounds.Entries(edits[0]).Any(pin => Same(pin.Button, focus))) return;
            if (live() && GetForegroundWindow() == window && Same(AutomationElement.FocusedElement, focus))
            {
                edits[0].SetFocus();
                Thread.Sleep(90);
            }
            return;
        }
    }

    internal static byte[]? Open(nint window, AutomationElement box, PinnedBounds.Entry entry, Func<bool> live)
    {
        if (!entry.Button.TryGetCurrentPattern(ExpandCollapsePattern.Pattern, out var pattern) ||
            ((ExpandCollapsePattern)pattern).Current.ExpandCollapseState != ExpandCollapseState.Collapsed ||
            !live() || !box.Current.HasKeyboardFocus || GetForegroundWindow() != window) return null;
        int pid = box.Current.ProcessId;
        var original = box.Current.BoundingRectangle;
        var tile = entry.Button.Current.BoundingRectangle;
        ((ExpandCollapsePattern)pattern).Expand();
        long start = Stopwatch.GetTimestamp();
        while (Stopwatch.GetElapsedTime(start).TotalMilliseconds < 2400 && GetForegroundWindow() == window)
        {
            Thread.Sleep(65);
            var dialog = AutomationElement.FocusedElement;
            if (dialog == null || dialog.Current.ProcessId != pid || dialog.Current.FrameworkId != "Chrome" ||
                dialog.Current.ControlType != ControlType.Window ||
                dialog.GetCurrentPropertyValue(AutomationElement.IsDialogProperty) is not true ||
                !Active(dialog, window)) continue;
            var close = Children(dialog, ControlType.Button).Where(b => CloseLabel(b.Current.Name)).ToArray();
            if (close.Length != 1 || !close[0].TryGetCurrentPattern(InvokePattern.Pattern, out var action)) continue;
            try
            {
                for (int attempt = 0; attempt < 12 && live() && Active(dialog, window); attempt++)
                {
                    var views = Children(dialog, ControlType.Image).Where(e =>
                        e.Current.BoundingRectangle is { Width: > 96, Height: > 96 }).ToArray();
                    if (views.Length > 1) return null;
                    if (views.Length == 0) { Thread.Sleep(80); continue; }
                    var image = views[0];
                    var rect = image.Current.BoundingRectangle;
                    if (!dialog.Current.BoundingRectangle.Contains(rect) ||
                        Math.Max(rect.Width, rect.Height) <= Math.Max(entry.Bounds.Width, entry.Bounds.Height)) return null;
                    Thread.Sleep(attempt == 0 ? 240 : 80);
                    if (!live() || !Active(dialog, window) || rect != image.Current.BoundingRectangle) continue;
                    var bytes = VisibleTile.Read(window, rect, detail: true);
                    if (bytes != null && live() && Active(dialog, window) && !image.Current.IsOffscreen &&
                        rect == image.Current.BoundingRectangle) return bytes;
                }
            }
            finally
            {
                // A deliberate focus change by the user always wins.
                if (Active(dialog, window) && CloseLabel(close[0].Current.Name))
                {
                    ((InvokePattern)action).Invoke();
                    Restore(window, pid, original, tile, live);
                }
            }
            return null;
        }
        return null;
    }

    internal static bool Removed(string[] before, string[] after, string key) =>
        before.Length == after.Length + 1 && before.Count(x => x == key) == 1 &&
        before.Where(x => x != key).SequenceEqual(after);

    private static void ReturnToEditor(nint window, AutomationElement box, Func<bool> live)
    {
        // When the last remove button disappears, Chrome may put focus on
        // the page. Never steal it from another editor, tab or window.
        var page = AutomationElement.FocusedElement;
        if (page == null || page.Current.ControlType != ControlType.Document ||
            page.Current.ProcessId != box.Current.ProcessId) return;
        var node = box;
        for (int depth = 0; node != null && depth < 32; depth++)
        {
            if (Same(node, page))
            {
                if (live() && GetForegroundWindow() == window && Same(AutomationElement.FocusedElement, page) &&
                    box.Current.IsEnabled && !box.Current.IsOffscreen && !box.Current.IsPassword) box.SetFocus();
                return;
            }
            node = TreeWalker.RawViewWalker.GetParent(node);
        }
    }

    internal static bool Remove(nint window, AutomationElement box, PinnedBounds.Entry entry,
        string[] before, Func<bool> live)
    {
        if (entry.Remove is not { } button || !button.TryGetCurrentPattern(InvokePattern.Pattern, out var action) ||
            !button.Current.IsEnabled || button.Current.IsOffscreen || !live() || !box.Current.HasKeyboardFocus ||
            GetForegroundWindow() != window) return false;
        ((InvokePattern)action).Invoke();
        // Never retry the action. Wait for the specific tile to vanish.
        for (int attempt = 0; attempt < 14 && live() && GetForegroundWindow() == window; attempt++)
        {
            Thread.Sleep(55);
            var after = PinnedBounds.Entries(box).Select(x => x.Key).ToArray();
            if (!Removed(before, after, entry.Key)) continue;
            if (box.Current.IsOffscreen || !box.Current.IsEnabled || GetForegroundWindow() != window) return false;
            try
            {
                if (!entry.Button.Current.IsOffscreen) continue;
            }
            catch (ElementNotAvailableException) { }
            try { ReturnToEditor(window, box, live); }
            catch (ElementNotAvailableException) { /* Removal was already verified. */ }
            return true;
        }
        return false;
    }
}
