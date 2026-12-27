using System.Windows;
using InputLink;
using Pin = InputLink.PastedImage.Pin;

internal static class ScrollChecks
{
    private static void Require(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }

    internal static void Run()
    {
        // Recreate a composer crossing the overflow threshold at six images.
        var panel = new Rect(1237, 788, 667, 228);
        var edit = new Rect(1249, 932, 643, 40);
        var scroll = new Rect(1237, 796, 667, 130);
        Require(PinnedBounds.ScrollBounds(panel, edit, scroll) &&
            !PinnedBounds.ScrollBounds(panel, edit, edit) &&
            !PinnedBounds.ScrollBounds(panel, edit, new Rect(1237, 796, 220, 130)) &&
            !PinnedBounds.ScrollBounds(panel, edit, new Rect(1236, 796, 667, 130)) &&
            !PinnedBounds.ScrollBounds(panel, edit, new Rect(1237, 796, 667, 138)) &&
            !PinnedBounds.ScrollBounds(panel, edit, Rect.Empty), "Constrain the horizontal strip to this composer");
        bool Visible(Rect image) => PinnedBounds.Fits(panel, edit, image, image, image) &&
            PinnedBounds.FullyVisible(scroll, image, image, image);
        Rect Tile(int index, int offset) => new(1249 + index * 130 - offset, 800, 122, 122);
        var indices = Enumerable.Range(0, 6);
        Require(indices.Where(i => Visible(Tile(i, 0))).SequenceEqual([0, 1, 2, 3, 4]) &&
            indices.Where(i => Visible(Tile(i, 65))).SequenceEqual([1, 2, 3, 4]) &&
            indices.Where(i => Visible(Tile(i, 130))).SequenceEqual([1, 2, 3, 4, 5]) &&
            !Visible(Tile(5, 116)) && !Visible(Tile(0, 13)), "Never sample a cropped or hidden tile");
        var edge = Tile(0, 12);
        var outside = Tile(0, 13);
        Require(!PinnedBounds.FullyVisible(scroll, edge, outside, edge) &&
            !PinnedBounds.FullyVisible(scroll, edge, edge, outside), "Tile and trigger must also fit the viewport");
        var origin = Tile(1, 0);
        var moved = Tile(1, 85);
        Require(DraftViewer.TriggerFits(origin, moved, scroll) &&
            !DraftViewer.TriggerFits(origin, moved, null) &&
            !DraftViewer.TriggerFits(origin, outside, scroll) &&
            !DraftViewer.TriggerFits(origin, new Rect(moved.X, moved.Y + 1, 122, 122), scroll) &&
            !DraftViewer.TriggerFits(origin, new Rect(moved.X, moved.Y, 121, 122), scroll),
            "Only horizontal motion is allowed when the viewer restores a button");

        var pins = indices.Select(i => new Pin($"b{i}", $"c{i}")).ToArray();
        var rest = pins.Where(p => p != pins[2]).ToArray();
        Require(DraftViewer.RemovedExactly(pins, rest, pins[2]) &&
            DraftViewer.RemovedExactly([pins[0]], [], pins[0]) &&
            !DraftViewer.RemovedExactly(pins, pins[1..], pins[2]) &&
            !DraftViewer.RemovedExactly(pins, [.. rest[..4], new("b5", "replaced")], pins[2]) &&
            !DraftViewer.RemovedExactly(pins, rest.Reverse().ToArray(), pins[2]) &&
            !DraftViewer.RemovedExactly(pins, rest[..4], pins[2]) &&
            !DraftViewer.RemovedExactly([pins[0], new("b1", "c0")], [pins[0]], new("b1", "c0")) &&
            !DraftViewer.RemovedExactly([pins[0], new("b0", "c1")], [pins[0]], new("b0", "c1")) &&
            !DraftViewer.RemovedExactly(pins, null, pins[2]) &&
            !DraftViewer.RemovedExactly(null, rest, pins[2]), "Verify removal by all UIA button and image IDs");
    }
}
