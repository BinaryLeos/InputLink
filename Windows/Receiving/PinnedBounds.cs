using System.Windows;
using System.Windows.Automation;

namespace InputLink;

// Chromium exposes composer attachments as image buttons above the ProseMirror
// Edit. Only the direct composer is a valid scope. Never search the Document.
internal static class PinnedBounds
{
    internal sealed record Entry(string Key, Rect Bounds, AutomationElement Button, AutomationElement? Remove,
        string ChildKey = "");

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

    private static bool Measured(Rect r) => !r.IsEmpty && r.Width > 0 && r.Height > 0 &&
        double.IsFinite(r.Left) && double.IsFinite(r.Top) && double.IsFinite(r.Right) && double.IsFinite(r.Bottom);

    // The composer may genuinely shrink to the height of the editor when
    // the last attachment disappears. A missing/invalid layout is different.
    internal static bool Readable(Rect panel, Rect edit) =>
        Measured(panel) && Measured(edit) && panel.Contains(edit) &&
        panel.Height <= edit.Height + 640 && panel.Width <= edit.Width + 240;

    internal static bool Fits(Rect panel, Rect edit, Rect image, Rect button, Rect tile)
    {
        if (!Readable(panel, edit) ||
            !panel.Contains(image) || image.Width is < 32 or > 384 || image.Height is < 32 or > 384 ||
            image.Width > image.Height * 3 || image.Height > image.Width * 3 ||
            image.Bottom > edit.Top + 1 || edit.Top - image.Bottom > 320 ||
            image.Left < edit.Left - 24 || image.Right > edit.Right + 24) return false;
        bool SameTile(Rect r) => !r.IsEmpty && Math.Abs(r.Left - image.Left) <= 5 &&
            Math.Abs(r.Top - image.Top) <= 5 && Math.Abs(r.Right - image.Right) <= 5 &&
            Math.Abs(r.Bottom - image.Bottom) <= 5;
        return SameTile(button) && SameTile(tile);
    }

    internal static Rect Interior(Rect image, Rect button, Rect tile)
    {
        image.Inflate(-2, -2);
        return Rect.Intersect(Rect.Intersect(image, button), tile);
    }

    // A verified button can still be opened while a sibling is obscured.
    // Callers inferring a deletion or paste also need the completeness flag.
    internal static IReadOnlyList<Entry> Entries(AutomationElement box) => Entries(box, out _);

    internal static IReadOnlyList<Entry> Entries(AutomationElement box, out bool incomplete)
    {
        incomplete = true;
        var info = box.Current;
        if (info.FrameworkId != "Chrome" || info.IsPassword || !info.IsEnabled || info.IsOffscreen ||
            info.ControlType != ControlType.Edit || !info.ClassName.Split(' ').Contains("ProseMirror")) return [];
        var walker = TreeWalker.RawViewWalker;
        var panel = walker.GetParent(box);
        if (panel == null || panel.Current.ControlType == ControlType.Document || panel.Current.IsOffscreen ||
            panel.Current.ProcessId != info.ProcessId) return [];
        var edit = info.BoundingRectangle;
        var view = panel.Current.BoundingRectangle;
        if (!Readable(view, edit)) return [];
        // Fetch the image geometry together. Do not ask for labels of images,
        // editor text or any content outside the immediate composer.
        var request = new CacheRequest();
        request.Add(AutomationElement.BoundingRectangleProperty);
        request.Add(AutomationElement.ProcessIdProperty);
        request.Add(AutomationElement.IsOffscreenProperty);
        AutomationElementCollection hits;
        using (request.Activate())
            hits = panel.FindAll(TreeScope.Descendants,
                new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Image));
        var result = new List<Entry>();
        var ambiguous = new HashSet<string>();
        incomplete = false;
        foreach (AutomationElement child in hits)
        {
            var image = child.Cached;
            if (image.ProcessId != info.ProcessId) continue;
            var bounds = image.BoundingRectangle;
            // Ignore toolbar icons. During a UIA rebuild the image can
            // temporarily lose its own geometry while its button remains.
            if (Measured(bounds) && (bounds.Width < 32 || bounds.Height < 32 || bounds.Top >= edit.Top)) continue;
            var button = walker.GetParent(child);
            if (button == null || button.Current.ControlType != ControlType.Button) continue;
            var tile = walker.GetParent(button);
            if (tile == null || !AutomationElement.Equals(walker.GetParent(tile), panel)) continue;
            var trigger = button.Current.BoundingRectangle;
            var container = tile.Current.BoundingRectangle;
            if (!Measured(bounds) && Measured(trigger) &&
                (trigger.Width < 32 || trigger.Height < 32 || trigger.Top >= edit.Top)) continue;
            if (image.IsOffscreen || !Fits(view, edit, bounds, trigger, container))
            {
                incomplete = true;
                continue;
            }
            var rid = button.GetRuntimeId();
            if (rid is not { Length: > 0 } || !button.Current.IsEnabled || button.Current.IsOffscreen)
            {
                incomplete = true;
                continue;
            }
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
            bounds = Interior(bounds, trigger, container);
            if (bounds.IsEmpty) { incomplete = true; continue; }
            string key = string.Join('.', rid);
            foreach (var other in result)
            {
                if (other.Key != key && !other.Bounds.IntersectsWith(bounds)) continue;
                ambiguous.Add(key);
                ambiguous.Add(other.Key);
            }
            var childId = child.GetRuntimeId();
            result.Add(new Entry(key, bounds, button, remove,
                childId is { Length: > 0 } ? string.Join('.', childId) : ""));
            // Bound work on pathological providers. The transport caps the
            // visible strip at eight pictures, not the entire composer.
            if (result.Count >= 64) throw new InvalidOperationException();
        }
        result.RemoveAll(t => ambiguous.Contains(t.Key));
        if (ambiguous.Count > 0) incomplete = true;
        return result;
    }

    internal static IReadOnlyList<(int Position, Rect Bounds)> Find(AutomationElement box) =>
        Entries(box).Select(entry => (-1, entry.Bounds)).ToArray();
}
