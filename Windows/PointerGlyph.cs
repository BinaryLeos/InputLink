using System.Windows;
using System.Windows.Media;

namespace InputLink;

// The preview and the click-through window use exactly the same vector paths.
internal sealed class PointerGlyph : FrameworkElement
{
    private static readonly Geometry Arrow = ArrowGeometry();
    internal const double GridSize = 44;
    internal const double Tip = 4;
    private PointerSettings appearance = PointerSettings.Default;
    private bool flipX, flipY;

    internal PointerSettings Appearance
    {
        get => appearance;
        set
        {
            if (appearance == value) return;
            if (appearance.Size != value.Size) InvalidateMeasure();
            appearance = value;
            InvalidateVisual();
        }
    }

    internal void Orient(bool x, bool y)
    {
        if (flipX == x && flipY == y) return;
        flipX = x;
        flipY = y;
        InvalidateVisual();
    }

    protected override Size MeasureOverride(Size availableSize) => new(appearance.Size, appearance.Size);

    private static Geometry ArrowGeometry()
    {
        var arrow = Geometry.Parse("M 4,4 L 35,22 Q 36.5,23 34.6,23.6 L 23,25.4 " +
            "L 29.5,36.4 Q 30,37.3 29,37.8 L 24.3,40 Q 23.4,40.4 22.9,39.5 " +
            "L 16.7,28.1 L 8.9,36.2 Q 7.6,37.5 7.4,35.7 Z");
        arrow.Freeze();
        return arrow;
    }

    protected override void OnRender(DrawingContext dc)
    {
        double side = Math.Min(ActualWidth, ActualHeight);
        if (side <= 0) return;
        double scale = side / GridSize;
        dc.PushTransform(new MatrixTransform(flipX ? -scale : scale, 0, 0, flipY ? -scale : scale,
            (ActualWidth - side) / 2 + (flipX ? side : 0), (ActualHeight - side) / 2 + (flipY ? side : 0)));
        uint rgb = appearance.Rgb;
        var accent = new SolidColorBrush(Color.FromRgb((byte)(rgb >> 16), (byte)(rgb >> 8), (byte)rgb));
        var edge = new SolidColorBrush(Color.FromArgb(215, 14, 24, 42));
        if (appearance.Shape == PointerShape.Arrow)
        {
            dc.DrawGeometry(null, new Pen(edge, 6) { LineJoin = PenLineJoin.Round }, Arrow);
            dc.DrawGeometry(accent, new Pen(Brushes.White, 3) { LineJoin = PenLineJoin.Round }, Arrow);
            dc.DrawGeometry(accent, null, Arrow);
        }
        else
        {
            Point centre = new(22, 22);
            // Composite the three overlapping strokes once so they share one opacity.
            dc.PushOpacity((100 - appearance.RingTransparency) / 100.0);
            dc.DrawEllipse(null, new Pen(edge, 9), centre, 17, 17);
            dc.DrawEllipse(null, new Pen(Brushes.White, 6.5), centre, 17, 17);
            dc.DrawEllipse(null, new Pen(accent, 3.8), centre, 17, 17);
            dc.Pop();

            // Keep the hotspot legible on both backgrounds without covering small targets.
            double dot = Math.Clamp(2.25 * scale, 1.75, 2.75) / scale;
            double line = 1 / scale;
            dc.DrawEllipse(edge, null, centre, dot + 2 * line, dot + 2 * line);
            dc.DrawEllipse(Brushes.White, null, centre, dot + line, dot + line);
            dc.DrawEllipse(accent, null, centre, dot, dot);
        }
        dc.Pop();
    }
}
