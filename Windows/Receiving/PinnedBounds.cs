using System.Windows;
using System.Windows.Automation;

namespace InputLink;

// Chromium exposes composer attachments as image buttons above the ProseMirror
// Edit. Only the direct composer is a valid scope. Never search the Document.
internal static class PinnedBounds
{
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

    internal static IReadOnlyList<(int Position, Rect Bounds)> Find(AutomationElement box)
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
        var result = new List<(int Position, Rect Bounds)>();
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
            bounds.Inflate(-2, -2);
            if (result.Any(t => t.Bounds.IntersectsWith(bounds))) return [];
            result.Add((-1, bounds));
            if (result.Count == 8) break;
        }
        return result;
    }
}
