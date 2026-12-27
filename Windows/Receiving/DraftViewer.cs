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

    private static bool Transient(Exception ex) =>
        ex is ElementNotAvailableException or InvalidOperationException or COMException;

    internal static bool CloseLabel(string label) =>
        label.Trim().ToLowerInvariant() is "关闭查看器" or "关闭图片查看器" or "close viewer" or "close image viewer";

    private static AutomationElement[] Children(AutomationElement scope, ControlType type) =>
        scope.FindAll(TreeScope.Descendants, new PropertyCondition(AutomationElement.ControlTypeProperty, type))
            .Cast<AutomationElement>().Where(e => !e.Current.IsOffscreen && e.Current.ProcessId == scope.Current.ProcessId)
            .ToArray();

    // Chromium can briefly focus the editor and then transfer focus back
    // to the thumbnail as its exit animation ends.
    internal sealed class FocusTiming
    {
        private bool? editor;
        private long since;

        internal void Reset() => editor = null;

        internal bool Settled(bool editing, long now)
        {
            if (editor != editing) { editor = editing; since = now; }
            return now - since >= (editing ? 150 : 80);
        }
    }

    // Restoring keyboard focus may horizontally scroll the same button.
    // Only its X coordinate may change, inside the original viewport.
    internal static bool TriggerFits(Rect original, Rect current, Rect? viewport) =>
        viewport is { } area ? area.Contains(current) && area.Contains(original) &&
            original.Top == current.Top && original.Size == current.Size : original == current;

    // Chrome rebuilds the accessibility subtree as a modal opens and closes.
    // Recover only from the same focused thumbnail in its original composer.
    private static void Restore(nint window, int pid, int[] editorId, Rect original, Rect tile,
        PinnedBounds.Entry entry, Func<bool> live)
    {
        var walker = TreeWalker.RawViewWalker;
        // The modal disappears before the viewer finishes restoring its
        // trigger. Focusing the editor earlier is undone by Chromium.
        Thread.Sleep(260);
        var timing = new FocusTiming();
        var lastTrigger = Rect.Empty;
        bool requested = false;
        long start = Stopwatch.GetTimestamp();
        while (GetForegroundWindow() == window && live() && Stopwatch.GetElapsedTime(start).TotalMilliseconds < 1050)
        {
            Thread.Sleep(45);
            AutomationElement edit;
            try
            {
                var focus = AutomationElement.FocusedElement;
                if (focus == null) { timing.Reset(); continue; }
                var info = focus.Current;
                if (info.ProcessId != pid) return;
                if (info.ControlType == ControlType.Window || info.ControlType == ControlType.Document ||
                    !info.HasKeyboardFocus) { timing.Reset(); continue; }
                if (info.ControlType == ControlType.Edit)
                {
                    if (!editorId.SequenceEqual(focus.GetRuntimeId()) || info.IsPassword) return;
                    if (timing.Settled(true, Environment.TickCount64)) return;
                    continue;
                }
                if (info.ControlType != ControlType.Button) return;
                // A closing viewer button or a still moving trigger is not
                // a focus target. Only observe until the exact trigger settles.
                var trigger = info.BoundingRectangle;
                if (!TriggerFits(tile, trigger, entry.Viewport) || string.Join('.', focus.GetRuntimeId()) != entry.Key)
                {
                    timing.Reset();
                    continue;
                }
                if (trigger != lastTrigger) { timing.Reset(); lastTrigger = trigger; }
                if (requested || !timing.Settled(false, Environment.TickCount64)) continue;
                var container = walker.GetParent(focus);
                if (container == null || container.Current.ProcessId != pid || container.Current.ControlType == ControlType.Document)
                    return;
                var panel = walker.GetParent(container);
                if (panel == null || panel.Current.ProcessId != pid || panel.Current.ControlType == ControlType.Document)
                    return;
                if (entry.Viewport is { } viewport)
                {
                    if (!PinnedBounds.HorizontalGroup(panel, pid) || panel.Current.BoundingRectangle != viewport) continue;
                    panel = walker.GetParent(panel);
                    if (panel == null || panel.Current.ProcessId != pid || panel.Current.ControlType == ControlType.Document ||
                        !PinnedBounds.ScrollBounds(panel.Current.BoundingRectangle, original, viewport))
                        return;
                }
                var edits = panel.FindAll(TreeScope.Children,
                    new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Edit));
                if (edits.Count != 1 || !editorId.SequenceEqual(edits[0].GetRuntimeId()) ||
                    edits[0].Current.BoundingRectangle != original ||
                    !PinnedBounds.Entries(edits[0]).Any(pin => pin.Key == entry.Key && pin.ChildKey == entry.ChildKey &&
                        pin.Viewport == entry.Viewport && Same(pin.Button, focus) &&
                        pin.Button.Current.BoundingRectangle == trigger)) continue;
                edit = edits[0];
                if (!live() || GetForegroundWindow() != window || !Same(AutomationElement.FocusedElement, focus)) return;
            }
            catch (Exception ex) when (Transient(ex)) { timing.Reset(); continue; }
            // Never replay SetFocus. The caller verifies the actual focused
            // editor and complete text before replying to the phone.
            edit.SetFocus();
            requested = true;
        }
    }

    // The image can appear before the dialog reaches its final size. Poll the
    // already opened viewer, never replay Expand, and never read outside the
    // confirmed, stable rectangle of its single visible image.
    internal static byte[]? ReadStable(Func<bool> active, Func<Rect> bounds, Func<Rect, byte[]?> capture)
    {
        var previous = Rect.Empty;
        long start = Stopwatch.GetTimestamp();
        while (Stopwatch.GetElapsedTime(start).TotalMilliseconds < 2200)
        {
            try
            {
                if (!active()) return null;
                var area = bounds();
                if (!area.IsEmpty && area == previous)
                {
                    if (!active()) return null;
                    var data = capture(area);
                    if (!active()) return null;
                    if (data != null && bounds() == area) return active() ? data : null;
                }
                previous = area;
            }
            catch (Exception ex) when (Transient(ex)) { previous = Rect.Empty; }
            int settle = Stopwatch.GetElapsedTime(start).TotalMilliseconds < 100 ? 240 : 120;
            Thread.Sleep(previous.IsEmpty ? 65 : settle);
        }
        return null;
    }

    internal static byte[]? Open(nint window, AutomationElement box, PinnedBounds.Entry entry, Func<bool> live)
    {
        if (!entry.Button.TryGetCurrentPattern(ExpandCollapsePattern.Pattern, out var pattern) ||
            ((ExpandCollapsePattern)pattern).Current.ExpandCollapseState != ExpandCollapseState.Collapsed ||
            !live() || !box.Current.HasKeyboardFocus || GetForegroundWindow() != window) return null;
        int pid = box.Current.ProcessId;
        // The old element can become unavailable during the modal even
        // when its runtime ID survives the accessibility tree rebuild.
        var editorId = box.GetRuntimeId();
        if (editorId is not { Length: > 0 }) return null;
        var original = box.Current.BoundingRectangle;
        var tile = entry.Button.Current.BoundingRectangle;
        ((ExpandCollapsePattern)pattern).Expand();
        long start = Stopwatch.GetTimestamp();
        while (Stopwatch.GetElapsedTime(start).TotalMilliseconds < 2400 && GetForegroundWindow() == window)
        {
            Thread.Sleep(65);
            AutomationElement dialog;
            try
            {
                var focus = AutomationElement.FocusedElement;
                if (focus == null || focus.Current.ProcessId != pid || focus.Current.FrameworkId != "Chrome" ||
                    focus.Current.ControlType != ControlType.Window ||
                    focus.GetCurrentPropertyValue(AutomationElement.IsDialogProperty) is not true ||
                    !Active(focus, window) || CloseButton(focus) == null) continue;
                dialog = focus;
            }
            catch (Exception ex) when (Transient(ex)) { continue; }
            AutomationElement? observed = null;
            Rect Bounds()
            {
                var views = Children(dialog, ControlType.Image).Where(e =>
                    e.Current.BoundingRectangle is { Width: > 96, Height: > 96 }).ToArray();
                if (views.Length != 1) return Rect.Empty;
                var prior = observed;
                observed = views[0];
                if (prior != null && !Same(prior, observed)) return Rect.Empty;
                var rect = views[0].Current.BoundingRectangle;
                return dialog.Current.BoundingRectangle.Contains(rect) &&
                    Math.Max(rect.Width, rect.Height) > Math.Max(entry.Bounds.Width, entry.Bounds.Height)
                    ? rect : Rect.Empty;
            }
            try
            {
                return ReadStable(() => live() && Active(dialog, window), Bounds,
                    area => VisibleTile.Read(window, area, detail: true));
            }
            finally
            {
                // The close control can be rebuilt while loading. Reacquire
                // it in this exact dialog, and never invoke it a second time.
                if (FindClose(dialog, window) is { } close)
                {
                    try { close.Invoke(); }
                    catch (Exception ex) when (Transient(ex)) { }
                    try { Restore(window, pid, editorId, original, tile, entry, live); }
                    catch (Exception ex) when (Transient(ex)) { }
                }
            }
        }
        return null;
    }

    private static InvokePattern? CloseButton(AutomationElement dialog)
    {
        var candidates = Children(dialog, ControlType.Button).Where(b => CloseLabel(b.Current.Name)).ToArray();
        return candidates.Length == 1 && candidates[0].TryGetCurrentPattern(InvokePattern.Pattern, out var action)
            ? (InvokePattern)action : null;
    }

    private static InvokePattern? FindClose(AutomationElement dialog, nint window)
    {
        for (int attempt = 0; attempt < 3; attempt++)
        {
            try
            {
                if (attempt > 0) Thread.Sleep(45);
                if (!Active(dialog, window)) break;
                if (CloseButton(dialog) is { } close) return Active(dialog, window) ? close : null;
            }
            catch (Exception ex) when (Transient(ex)) { }
        }
        return null;
    }

    internal static bool Removed(string[] before, string[] after, string key) =>
        before.Length == after.Length + 1 && before.Count(x => x == key) == 1 &&
        before.Where(x => x != key).SequenceEqual(after);

    internal static bool RemovedBySource(string[] before, string[] after, string expected) =>
        before.Length <= 8 && before.All(key => key.Length == 64) &&
        before.Distinct().Count() == before.Length && Removed(before, after, expected);

    // The visible strip can retain its count and change its neighbours
    // after a removal. Require the full, ordered set, including clipped
    // siblings. A replacement, reused button or missing child is ambiguous.
    internal static bool RemovedExactly(PastedImage.Pin[]? before, PastedImage.Pin[]? after, PastedImage.Pin pin) =>
        before != null && after != null && before.All(p => !string.IsNullOrEmpty(p.Button) && !string.IsNullOrEmpty(p.Child)) &&
        before.Select(p => p.Button).Distinct().Count() == before.Length &&
        before.Select(p => p.Child).Distinct().Count() == before.Length &&
        before.Length == after.Length + 1 && before.Where(p => p != pin).SequenceEqual(after);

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
        string[] before, Func<bool> live, Func<PinnedBounds.Entry, bool>? verifySource = null,
        Func<PinnedBounds.Entry, string>? readSource = null)
    {
        if (entry.Remove == null || !live() || !box.Current.HasKeyboardFocus || GetForegroundWindow() != window)
            return false;
        var current = PinnedBounds.Entries(box, out bool clipped, out var original);
        var selected = current.SingleOrDefault(p => p.Key == entry.Key && p.ChildKey == entry.ChildKey &&
            p.Bounds == entry.Bounds && Same(p.Button, entry.Button));
        var pin = new PastedImage.Pin(entry.Key, entry.ChildKey);
        // Only a complete strip can prove removal after the application
        // recreates the remaining buttons. Never infer it from count alone.
        var sources = readSource != null && verifySource != null && !clipped && current.Count <= 8 &&
            original?.Length == current.Count ? current.Select(readSource).ToArray() : null;
        if (original == null || !original.Contains(pin) || !before.SequenceEqual(current.Select(p => p.Key)) ||
            selected?.Remove is not { } button || !Same(button, entry.Remove) ||
            !button.TryGetCurrentPattern(InvokePattern.Pattern, out var action) ||
            !button.Current.IsEnabled || button.Current.IsOffscreen ||
            verifySource != null && !verifySource(selected) || !live() || !box.Current.HasKeyboardFocus ||
            GetForegroundWindow() != window) return false;
        ((InvokePattern)action).Invoke();
        // Never retry the action. Wait for the specific tile to vanish.
        for (int attempt = 0; attempt < 14 && live() && GetForegroundWindow() == window; attempt++)
        {
            Thread.Sleep(55);
            if (!live() || GetForegroundWindow() != window) return false;
            bool sourceConfirmed = false;
            try
            {
                var remaining = PinnedBounds.Entries(box, out bool partial, out var after);
                if (sources != null && !partial && after?.Length == remaining.Count &&
                    sources.Length == remaining.Count + 1)
                    sourceConfirmed = RemovedBySource(sources, remaining.Select(readSource!).ToArray(),
                        sources[Array.IndexOf(before, entry.Key)]);
                if (!sourceConfirmed && !RemovedExactly(original, after, pin)) continue;
            }
            catch (Exception ex) when (Transient(ex)) { continue; }
            if (!live() || box.Current.IsOffscreen || !box.Current.IsEnabled || GetForegroundWindow() != window) return false;
            try
            {
                if (!sourceConfirmed && !entry.Button.Current.IsOffscreen) continue;
            }
            catch (ElementNotAvailableException) { }
            try { ReturnToEditor(window, box, live); }
            catch (ElementNotAvailableException) { /* Removal was already verified. */ }
            return true;
        }
        return false;
    }
}
