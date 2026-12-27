using System.Windows;
using System.Windows.Automation;

namespace InputLink;

// Chromium exposes composer attachments as image buttons above the ProseMirror
// Edit. Only the direct composer is a valid scope. Never search the Document.
internal static class PinnedBounds
{
    internal sealed record Entry(string Key, Rect Bounds, AutomationElement Button, AutomationElement? Remove,
        string ChildKey = "", Rect? Viewport = null);

    internal sealed record ScrollTarget(AutomationElement Group, Rect Viewport, Rect Target);

    // UIA reports a percentage of the available scroll range. Aim at the
    // middle of the strip to reveal neighbours as well as the requested card.
    internal static double? ScrollPercent(Rect viewport, Rect target, double current, double viewSize)
    {
        if (!Measured(viewport) || !Measured(target) || target.Width > viewport.Width ||
            target.Top < viewport.Top || target.Bottom > viewport.Bottom ||
            !(current >= 0 && current <= 100) || !(viewSize > 0 && viewSize < 100)) return null;
        double extent = viewport.Width * (100 / viewSize - 1);
        double delta = target.X - viewport.X + (target.Width - viewport.Width) / 2;
        if (!double.IsFinite(extent) || extent < 1 || !double.IsFinite(delta)) return null;
        return Math.Clamp(current + delta * 100 / extent, 0, 100);
    }

    // An already visible, very wide composer may contain more than the
    // protocol's eight images per frame. Page the capture independently.
    internal static Entry[] Page(IReadOnlyList<Entry> entries, PastedImage.Pin? preferred)
    {
        int start = 0;
        if (entries.Count > 8 && preferred is { } target)
            for (int i = 0; i < entries.Count; ++i)
                if (entries[i].Key == target.Button && entries[i].ChildKey == target.Child)
                {
                    start = Math.Clamp(i - 3, 0, entries.Count - 8);
                    break;
                }
        return entries.Skip(start).Take(8).ToArray();
    }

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

    private static bool Tile(Rect edit, Rect image, Rect button, Rect tile)
    {
        if (!Measured(image) || image.Width is < 32 or > 384 || image.Height is < 32 or > 384 ||
            image.Width > image.Height * 3 || image.Height > image.Width * 3 ||
            image.Bottom > edit.Top + 1 || edit.Top - image.Bottom > 320) return false;
        bool SameTile(Rect r) => Measured(r) && Math.Abs(r.Left - image.Left) <= 5 &&
            Math.Abs(r.Top - image.Top) <= 5 && Math.Abs(r.Right - image.Right) <= 5 &&
            Math.Abs(r.Bottom - image.Bottom) <= 5;
        return SameTile(button) && SameTile(tile);
    }

    internal static bool Fits(Rect panel, Rect edit, Rect image, Rect button, Rect tile) =>
        Readable(panel, edit) && Tile(edit, image, button, tile) && panel.Contains(image) &&
        image.Left >= edit.Left - 24 && image.Right <= edit.Right + 24;

    // Chromium inserts one horizontal scroll group between the tiles and
    // composer when they overflow. It must span this editor, just above it.
    internal static bool ScrollBounds(Rect panel, Rect edit, Rect viewport) =>
        Readable(panel, edit) && Measured(viewport) && panel.Contains(viewport) &&
        viewport.Height is >= 32 and <= 448 && viewport.Bottom <= edit.Top + 1 &&
        edit.Top - viewport.Bottom <= 64 && Math.Abs(viewport.Left - edit.Left) <= 64 &&
        Math.Abs(viewport.Right - edit.Right) <= 64;

    internal static bool HorizontalGroup(AutomationElement group, int pid)
    {
        var info = group.Current;
        return info.ProcessId == pid && info.ControlType == ControlType.Group && info.IsEnabled &&
            !info.IsOffscreen && info.ClassName.Contains("scroll", StringComparison.OrdinalIgnoreCase) &&
            group.TryGetCurrentPattern(ScrollPattern.Pattern, out var raw) &&
            ((ScrollPattern)raw).Current.HorizontallyScrollable;
    }

    internal static bool FullyVisible(Rect viewport, Rect image, Rect button, Rect tile) =>
        viewport.Contains(image) && viewport.Contains(button) && viewport.Contains(tile);

    internal static Rect Interior(Rect image, Rect button, Rect tile)
    {
        image.Inflate(-2, -2);
        return Rect.Intersect(Rect.Intersect(image, button), tile);
    }

    // A verified button can still be opened while a sibling is obscured.
    // Callers inferring a deletion or paste also need the completeness flag.
    internal static IReadOnlyList<Entry> Entries(AutomationElement box) => Entries(box, out _);

    internal static IReadOnlyList<Entry> Entries(AutomationElement box, out bool incomplete) =>
        Entries(box, out incomplete, out _);

    // 'all' is identity evidence only. A clipped sibling contributes no
    // pixels, labels, actions or visible position, even when we know its ID.
    internal static IReadOnlyList<Entry> Entries(AutomationElement box, out bool incomplete,
        out PastedImage.Pin[]? all) => Entries(box, out incomplete, out all, -1, out _, false);

    internal static IReadOnlyList<Entry> Entries(AutomationElement box, out bool incomplete,
        out PastedImage.Pin[]? all, int index, out ScrollTarget? destination, bool paging = true)
    {
        incomplete = true;
        all = null;
        destination = null;
        Rect target = Rect.Empty;
        var info = box.Current;
        if (info.FrameworkId != "Chrome" || info.IsPassword || !info.IsEnabled || info.IsOffscreen ||
            info.ControlType != ControlType.Edit || !info.ClassName.Split(' ').Contains("ProseMirror")) return [];
        var walker = TreeWalker.RawViewWalker;
        var panel = walker.GetParent(box);
        if (panel == null || panel.Current.ControlType == ControlType.Document || panel.Current.IsOffscreen ||
            !panel.Current.IsEnabled ||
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
        var identities = new List<PastedImage.Pin>();
        var ambiguous = new HashSet<string>();
        AutomationElement? strip = null;
        Rect viewport = Rect.Empty;
        bool uncertain = false, clipped = false;
        foreach (AutomationElement child in hits)
        {
            var image = child.Cached;
            var bounds = image.BoundingRectangle;
            // Ignore toolbar icons. During a UIA rebuild the image can
            // temporarily lose its own geometry while its button remains.
            if (Measured(bounds) && (bounds.Width < 32 && bounds.Height < 32 || bounds.Top >= edit.Top)) continue;
            if (image.ProcessId != info.ProcessId) { uncertain = true; continue; }
            var button = walker.GetParent(child);
            if (button == null || button.Current.ControlType != ControlType.Button ||
                button.Current.ProcessId != info.ProcessId || !button.Current.IsEnabled)
            { uncertain = true; continue; }
            var tile = walker.GetParent(button);
            if (tile == null || tile.Current.ControlType == ControlType.Document ||
                tile.Current.ProcessId != info.ProcessId || !tile.Current.IsEnabled)
            { uncertain = true; continue; }
            var trigger = button.Current.BoundingRectangle;
            var container = tile.Current.BoundingRectangle;
            if (!Measured(bounds) && Measured(trigger) &&
                (trigger.Width < 32 || trigger.Height < 32 || trigger.Top >= edit.Top)) continue;
            var parent = walker.GetParent(tile);
            if (parent == null || !Tile(edit, bounds, trigger, container)) { uncertain = true; continue; }
            bool scrolling = !AutomationElement.Equals(parent, panel);
            if (scrolling && strip == null)
            {
                if (identities.Count != 0 || tile.Current.ControlType != ControlType.Group ||
                    !HorizontalGroup(parent, info.ProcessId) || !AutomationElement.Equals(walker.GetParent(parent), panel))
                { uncertain = true; continue; }
                viewport = parent.Current.BoundingRectangle;
                if (!ScrollBounds(view, edit, viewport)) { uncertain = true; continue; }
                strip = parent;
            }
            if (scrolling && (tile.Current.ControlType != ControlType.Group || !AutomationElement.Equals(parent, strip) ||
                    bounds.Top < viewport.Top || bounds.Bottom > viewport.Bottom) ||
                !scrolling && (strip != null || !Fits(view, edit, bounds, trigger, container)))
            { uncertain = true; continue; }
            var rid = button.GetRuntimeId();
            if (rid is not { Length: > 0 }) { uncertain = true; continue; }
            string key = string.Join('.', rid);
            var childId = child.GetRuntimeId();
            string childKey = childId is { Length: > 0 } ? string.Join('.', childId) : "";
            if (childKey.Length == 0) uncertain = true;
            if (identities.Count >= 64) throw new InvalidOperationException();
            if (identities.Count == index) target = bounds;
            identities.Add(new(key, childKey));
            if (scrolling && !FullyVisible(viewport, bounds, trigger, container))
            {
                clipped = true;
                continue;
            }
            if (image.IsOffscreen || button.Current.IsOffscreen || tile.Current.IsOffscreen ||
                !Fits(view, edit, bounds, trigger, container)) { uncertain = true; continue; }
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
                        (!scrolling || viewport.Contains(info2.BoundingRectangle)) &&
                        RemoveButton(bounds, info2.BoundingRectangle, info2.Name) &&
                        sibling.TryGetCurrentPattern(InvokePattern.Pattern, out _))
                    {
                        if (remove != null) { remove = null; break; }
                        remove = sibling;
                    }
                }
            }
            bounds = Interior(bounds, trigger, container);
            if (bounds.IsEmpty) { uncertain = true; continue; }
            foreach (var other in result)
            {
                if (other.Key != key && !other.Bounds.IntersectsWith(bounds)) continue;
                ambiguous.Add(key);
                ambiguous.Add(other.Key);
            }
            result.Add(new Entry(key, bounds, button, remove, childKey, scrolling ? viewport : null));
        }
        if (strip != null && (strip.Current.BoundingRectangle != viewport || !HorizontalGroup(strip, info.ProcessId)))
            return [];
        // A multiline Edit can itself expose ScrollPattern, even after its
        // last attachment was removed. Only a sibling group matters here.
        if (strip == null && identities.Count == 0 && panel.FindAll(TreeScope.Children, new AndCondition(
            new PropertyCondition(AutomationElement.ControlTypeProperty, ControlType.Group),
            new PropertyCondition(AutomationElement.IsScrollPatternAvailableProperty, true))).Count != 0)
            uncertain = true;
        foreach (var group in identities.GroupBy(p => p.Button).Where(g => g.Count() > 1))
            ambiguous.Add(group.Key);
        foreach (var group in identities.GroupBy(p => p.Child).Where(g => g.Key != "" && g.Count() > 1))
            foreach (var pin in group) ambiguous.Add(pin.Button);
        result.RemoveAll(t => ambiguous.Contains(t.Key));
        // At the fit boundary the scroll group can remain for its padding
        // alone. Only expose such an order when every direct group has a
        // verified button/image pair. It still can't prove a deletion.
        if (!uncertain && ambiguous.Count == 0 && (strip == null || clipped ||
            paging && strip.FindAll(TreeScope.Children, new PropertyCondition(
                AutomationElement.ControlTypeProperty, ControlType.Group)).Count == identities.Count))
            all = identities.ToArray();
        if (all != null && strip != null && !target.IsEmpty)
            destination = new(strip, viewport, target);
        incomplete = all == null || strip != null;
        return result;
    }

    internal static IReadOnlyList<(int Position, Rect Bounds)> Find(AutomationElement box) =>
        Entries(box).Select(entry => (-1, entry.Bounds)).ToArray();
}
