using System.Windows;
using System.Windows.Automation;

namespace InputLink;

// Chromium exposes composer attachments as image buttons above the ProseMirror
// Edit. Only the direct composer is a valid scope. Never search the Document.
internal static class PinnedBounds
{
    internal sealed record Entry(string Key, Rect Bounds, AutomationElement Button, AutomationElement? Remove);

    // The close button must belong to this very tile. A nearby composer
    // toolbar button, a preview or a send button is never an alternative.
    internal static bool RemoveButton(Rect image, Rect button, string name)
    {
        if (image.IsEmpty || button.IsEmpty || button.Width is < 10 or > 52 ||
            button.Height is < 10 or > 52 || button.Width > image.Width * .6 ||
            button.Height > image.Height * .6 || !image.IntersectsWith(button) ||
            Math.Abs(button.Right - image.Right) > button.Width * .8 ||
            Math.Abs(button.Top - image.Top) > button.Height * .8) return false;
        var label = name.Trim().ToLowerInvariant();
        return label.StartsWith("移除") || label.StartsWith("删除") ||
            label.StartsWith("remove ") || label.StartsWith("delete ") || label is "delete" or "remove";
    }

    internal static bool Fits(Rect panel, Rect edit, Rect image, Rect button, Rect tile)
    {
        if (panel.IsEmpty || edit.IsEmpty || !panel.Contains(edit) ||
            panel.Height > edit.Height + 640 || panel.Width > edit.Width + 240 ||
            !panel.Contains(image) || image.Width is < 32 or > 384 || image.Height is < 32 or > 384 ||
            image.Width > image.Height * 3 || image.Height > image.Width * 3 ||
            image.Bottom > edit.Top + 1 || edit.Top - image.Bottom > 320 ||
            image.Left < edit.Left - 24 || image.Right > edit.Right + 24) return false;
        bool SameTile(Rect r) => !r.IsEmpty && Math.Abs(r.Left - image.Left) <= 5 &&
            Math.Abs(r.Top - image.Top) <= 5 && Math.Abs(r.Right - image.Right) <= 5 &&
            Math.Abs(r.Bottom - image.Bottom) <= 5;
        return SameTile(button) && SameTile(tile);
    }

    internal static IReadOnlyList<Entry> Entries(AutomationElement box)
    {
        var info = box.Current;
        if (info.FrameworkId != "Chrome" || info.IsPassword || !info.IsEnabled || info.IsOffscreen ||
            info.ControlType != ControlType.Edit || !info.ClassName.Split(' ').Contains("ProseMirror")) return [];
        var walker = TreeWalker.RawViewWalker;
        var panel = walker.GetParent(box);
        if (panel == null || panel.Current.ControlType == ControlType.Document ||
            panel.Current.ProcessId != info.ProcessId) return [];
        var edit = info.BoundingRectangle;
        var view = panel.Current.BoundingRectangle;
        if (view.IsEmpty || edit.IsEmpty || !view.Contains(edit) || view.Top > edit.Top - 32 ||
            view.Height > edit.Height + 640 || view.Width > edit.Width + 240) return [];
        var hits = panel.FindAll(TreeScope.Descendants,
            new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Image));
        var result = new List<Entry>();
        foreach (AutomationElement child in hits)
        {
            var image = child.Current;
            if (image.ProcessId != info.ProcessId || image.IsOffscreen) continue;
            var button = walker.GetParent(child);
            if (button == null || button.Current.ControlType != ControlType.Button) continue;
            var tile = walker.GetParent(button);
            if (tile == null || !AutomationElement.Equals(walker.GetParent(tile), panel)) continue;
            var bounds = image.BoundingRectangle;
            if (!Fits(view, edit, bounds, button.Current.BoundingRectangle, tile.Current.BoundingRectangle)) continue;
            var rid = button.GetRuntimeId();
            if (rid is not { Length: > 0 } || !button.Current.IsEnabled || button.Current.IsOffscreen) continue;
            AutomationElement? remove = null;
            var siblings = tile.FindAll(TreeScope.Children,
                new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Button));
            // Chromium can expose a role=button as the parent of the image
            // in raw view but flatten it in FindAll(TreeScope.Children).
            if (siblings.Count is 1 or 2)
            {
                foreach (AutomationElement sibling in siblings)
                {
                    if (AutomationElement.Equals(button, sibling)) continue;
                    var info2 = sibling.Current;
                    if (info2.ProcessId == info.ProcessId && info2.IsEnabled && !info2.IsOffscreen &&
                        RemoveButton(bounds, info2.BoundingRectangle, info2.Name) &&
                        sibling.TryGetCurrentPattern(InvokePattern.Pattern, out _))
                    {
                        if (remove != null) { remove = null; break; }
                        remove = sibling;
                    }
                }
            }
            bounds.Inflate(-2, -2);
            if (result.Any(t => t.Bounds.IntersectsWith(bounds))) return [];
            result.Add(new Entry(string.Join('.', rid), bounds, button, remove));
            if (result.Count > 8) return [];
        }
        return result;
    }

    internal static IReadOnlyList<(int Position, Rect Bounds)> Find(AutomationElement box) =>
        Entries(box).Select(entry => (-1, entry.Bounds)).ToArray();
}
