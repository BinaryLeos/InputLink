using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using InputLink;

internal static class PointerDisplayChecks
{
    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException("Pointer: " + label);
    }

    internal static void Run()
    {
        foreach (bool remote in new[] { false, true })
        {
            Check(PointerOverlay.Enabled(PointerMode.Auto, remote) == remote, "Remote session detection");
            Check(PointerOverlay.Enabled(PointerMode.Always, remote), "Both session types");
            Check(!PointerOverlay.Enabled(PointerMode.Off, remote), "Disabled");
        }

        var screen = new MouseScreen(4, -1600, -200, 1600, 900);
        var glyph = new PointerGlyph();
        foreach (int size in new[] { 24, 35, 44, 64 })
        foreach (var shape in new[] { PointerShape.Ring, PointerShape.Arrow })
        {
            var style = PointerSettings.Default with { Shape = shape, Size = size };
            glyph.Appearance = style;
            glyph.Measure(new Size(200, 200));
            Check(glyph.DesiredSize == new Size(size, size), "Preview size");
            glyph.Arrange(new Rect(0, 0, size, size));
            glyph.UpdateLayout();
            var bitmap = new RenderTargetBitmap(size, size, 96, 96, PixelFormats.Pbgra32);
            bitmap.Render(glyph);
            var pixels = new int[size * size];
            bitmap.CopyPixels(pixels, size * 4, 0);
            Check(pixels.Any(p => (uint)p == 0xffff165b), "Brand colour");
            if (shape == PointerShape.Ring)
                Check(pixels[(size / 2) * size + size / 2] == 0, "Transparent centre");
            foreach (uint dpi in new uint[] { 96, 120, 144, 192 })
            foreach (int x in new[] { 0, 799, 1599 })
            foreach (int y in new[] { 0, 449, 899 })
            {
                var place = PointerPlacement.At(new(screen, x, y), style, dpi);
                bool arrow = shape == PointerShape.Arrow;
                Check(Math.Abs(place.Side - size * dpi / 96.0) <= 1, "DPI");
                Check(place.FlipX == (arrow && x == 1599) && place.FlipY == (arrow && y == 899), "Edge flip");
                double anchor = arrow ? place.Side * PointerGlyph.Tip / PointerGlyph.GridSize : place.Side / 2.0;
                double X = place.Left + (place.FlipX ? place.Side - anchor : anchor);
                double Y = place.Top + (place.FlipY ? place.Side - anchor : anchor);
                Check(Math.Abs(X - (screen.Left + x)) <= .5 && Math.Abs(Y - (screen.Top + y)) <= .5, "Hotspot");
            }
        }
        Console.WriteLine("Remote pointer modes, vector rendering, mixed DPI and mirrored hotspots OK");
    }
}
