using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Automation.Text;
using static System.Windows.Automation.Text.TextPatternRangeEndpoint;

namespace InputLink;

// Called only for the already identified WeChat composer. This code neither
// moves the real caret nor scrolls the editor. All coordinates are physical.
internal static class InlineBounds
{
    internal static IReadOnlyList<(int Position, Rect Bounds)> Find(
        AutomationElement box, TextSnapshot snapshot, int limit = 8)
    {
        var text = snapshot.Text;
        if (limit < 1 || !text.Contains('\uFFFC') || !snapshot.Valid()) return [];
        try
        {
            var info = box.Current;
            if (info.IsPassword || !info.IsEnabled || info.IsOffscreen || info.ControlType != ControlType.Edit ||
                info.FrameworkId != "Qt" || info.ClassName is not ("mmui::ChatInputField" or "ChatInputField") ||
                !box.TryGetCurrentPattern(TextPattern.Pattern, out var value)) return [];
            var view = info.BoundingRectangle;
            if (!Valid(view)) return [];
            var pattern = (TextPattern)value;
            var doc = pattern.DocumentRange;
            var raw = doc.GetText(Fields.MaxBytes + 1);
            if (raw.Length != text.Length ||
                FocusEditor.Normalize(raw).Replace('\u2028', '\n').Replace('\u2029', '\n') != text) return [];

            var result = new List<(int Position, Rect Bounds)>();
            int total = text.Count(c => c == '\uFFFC');
            if (total > MixedDraft.MaxObjects) return [];
            int attempts = 0;
            for (int pos = text.IndexOf('\uFFFC'); pos >= 0 && result.Count < limit && attempts++ < 16;
                pos = text.IndexOf('\uFFFC', pos + 1))
            {
                var range = doc.Clone();
                range.MoveEndpointByRange(End, doc, Start);
                if (pos != 0 && (range.MoveEndpointByUnit(End, TextUnit.Character, pos) != pos ||
                    range.GetText(pos + 1).Length != pos)) continue;
                range.MoveEndpointByRange(Start, range, End);
                if (range.MoveEndpointByUnit(End, TextUnit.Character, 1) != 1 || range.GetText(2) != "\uFFFC" ||
                    range.GetBoundingRectangles() is not [var glyph] || !Valid(glyph) || !view.IntersectsWith(glyph)) continue;
                if (Measure(view, glyph, point => Hit(pattern, range, point), true) is { } cell &&
                    range.GetBoundingRectangles() is [var after] && after == glyph)
                    result.Add((pos, cell));
            }
            // Some Qt versions omit the glyph rectangle altogether. Probe the
            // editor only, once for all missing objects. A point is not enough:
            // its exact offset must be U+FFFC and pass the same edge checks.
            if (result.Count < Math.Min(total, limit))
            {
                var seen = result.Select(x => x.Position).ToHashSet();
                var attemptsByPosition = new Dictionary<int, int>();
                foreach (var point in Seeds(view))
                {
                    if (result.Any(x => x.Bounds.Contains(point))) continue;
                    var hit = At(pattern, point);
                    if (hit == null) continue;
                    // Check this single unit before requesting the entire prefix.
                    // A large draft can have thousands of ordinary characters.
                    var marker = hit.Clone();
                    marker.ExpandToEnclosingUnit(TextUnit.Character);
                    if (marker.GetText(2) != "\uFFFC" || marker.CompareEndpoints(Start, hit, Start) != 0) continue;
                    var prefix = doc.Clone();
                    prefix.MoveEndpointByRange(End, hit, Start);
                    int pos = prefix.GetText(raw.Length + 1).Length;
                    if (pos >= raw.Length || raw[pos] != '\uFFFC' || seen.Contains(pos)) continue;
                    if (attemptsByPosition.GetValueOrDefault(pos) >= 2) continue;
                    attemptsByPosition[pos] = attemptsByPosition.GetValueOrDefault(pos) + 1;
                    if (Measure(view, new Rect(point, new Size()), p => Hit(pattern, marker, p), true) is { } cell)
                    {
                        seen.Add(pos);
                        result.Add((pos, cell));
                    }
                    if (result.Count >= Math.Min(total, limit)) break;
                }
                result.Sort((a, b) => a.Position.CompareTo(b.Position));
            }
            return box.Current.BoundingRectangle == view && pattern.DocumentRange.GetText(Fields.MaxBytes + 1) == raw
                ? result : [];
        }
        catch (Exception ex) when (ex is InvalidOperationException or ArgumentException or NotSupportedException
            or ElementNotAvailableException or ElementNotEnabledException or COMException or TimeoutException)
        {
            return [];
        }
    }

    private static bool Valid(Rect r) => r.Width is > 0 and <= 32768 && r.Height is > 0 and <= 32768 &&
        Math.Abs(r.X) < 1000000 && Math.Abs(r.Y) < 1000000;

    private static IEnumerable<Point> Seeds(Rect view)
    {
        // Large pictures usually match the first few samples. The second
        // pass is only needed for small pictures or objects out of view.
        foreach (int step in new[] { 96, 32 })
        {
            int cols = Math.Clamp((int)Math.Ceiling(view.Width / step), 1, step == 96 ? 4 : 12);
            int rows = Math.Clamp((int)Math.Ceiling(view.Height / step), 1, step == 96 ? 3 : 8);
            for (int y = 0; y < rows; y++)
                for (int x = 0; x < cols; x++)
                    yield return new Point(Math.Floor(view.X + (x + .5) * view.Width / cols),
                        Math.Floor(view.Y + (y + .5) * view.Height / rows));
        }
    }

    private static TextPatternRange? At(TextPattern pattern, Point point)
    {
        // QAccessibleTextWidget::offsetAtPoint uses Qt::ExactHit. Its provider
        // reports UIA_E_ELEMENTNOTAVAILABLE on whitespace outside a line.
        try { return pattern.RangeFromPoint(point); }
        catch (ElementNotAvailableException) { return null; }
    }

    private static bool Hit(TextPattern pattern, TextPatternRange image, Point point) =>
        At(pattern, point)?.CompareEndpoints(Start, image, Start) == 0;

    // Qt reports the font metrics of U+FFFC, not the embedded bitmap bounds.
    // Use that small glyph as a seed, then find the contiguous hit cell for
    // this exact offset. Different heights on one row can leave blank padding.
    internal static Rect? Measure(Rect view, Rect glyph, Func<Point, bool> hit, bool allowVerticalClip = false)
    {
        int x = (int)Math.Round(glyph.X + glyph.Width / 2);
        int y = (int)Math.Round(glyph.Y + glyph.Height / 2);
        if (!view.Contains(x, y) || !hit(new Point(x, y))) return null;

        int Edge(int dx, int dy, int span)
        {
            int inside = 0, outside = Math.Min(span, 2048);
            if (outside <= 1 || hit(new Point(x + dx * outside, y + dy * outside))) return -1;
            while (outside - inside > 1)
            {
                int n = (inside + outside) / 2;
                if (hit(new Point(x + dx * n, y + dy * n))) inside = n;
                else outside = n;
            }
            return inside;
        }

        int left = Edge(-1, 0, (int)(x - view.Left)), right = Edge(1, 0, (int)(view.Right - x) - 1);
        int top = Edge(0, -1, (int)(y - view.Top)), bottom = Edge(0, 1, (int)(view.Bottom - y) - 1);
        if (left < 0 || right < 0) return null;
        // Tall images often touch the top/bottom of a scrolled WeChat editor.
        // Both horizontal edges must be known. Accept only the visible interior,
        // with extra hit tests along the edges of the clipped portion.
        bool clipped = top < 0 || bottom < 0;
        if (clipped && !allowVerticalClip) return null;
        if (top < 0) top = (int)(y - view.Top);
        if (bottom < 0) bottom = (int)(view.Bottom - y) - 1;
        const int pad = 2;
        int width = left + right + 1 - 2 * pad, height = top + bottom + 1 - 2 * pad;
        if (width < 12 || height < 12 || width < 18 && height < 18) return null;
        var r = new Rect(x - left + pad, y - top + pad, width, height);
        if (clipped && (width < 24 || height < 24 ||
            !hit(new Point(r.Left, r.Y + height / 2)) || !hit(new Point(r.Right - 1, r.Y + height / 2)) ||
            !hit(new Point(r.X + width / 2, r.Top)) || !hit(new Point(r.X + width / 2, r.Bottom - 1)))) return null;
        return hit(r.TopLeft) && hit(new Point(r.Right - 1, r.Top)) &&
            hit(new Point(r.Left, r.Bottom - 1)) && hit(new Point(r.Right - 1, r.Bottom - 1)) &&
            hit(new Point(r.X + r.Width / 2, r.Y + r.Height / 2)) ? r : null;
    }
}
