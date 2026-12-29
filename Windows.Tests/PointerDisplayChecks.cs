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

    private static int[] Render(PointerGlyph glyph, PointerSettings style)
    {
        int size = style.Size;
        glyph.Appearance = style;
        glyph.Measure(new Size(200, 200));
        Check(glyph.DesiredSize == new Size(size, size), "Preview size");
        glyph.Arrange(new Rect(0, 0, size, size));
        glyph.UpdateLayout();
        var bitmap = new RenderTargetBitmap(size, size, 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(glyph);
        var pixels = new int[size * size];
        bitmap.CopyPixels(pixels, size * 4, 0);
        return pixels;
    }

    private static void CheckTransparency(PointerGlyph glyph, PointerSettings style)
    {
        int size = style.Size, middle = size / 2;
        var original = Render(glyph, style);
        Check(original.Any(p => (uint)p == 0xffff165b), "Brand colour");
        foreach (int transparency in new[] { 0, 1, 25, 50, 75, 99, 100 })
        {
            var pixels = Render(glyph, style with { RingTransparency = transparency });
            if (style.Shape == PointerShape.Arrow)
            {
                Check(original.SequenceEqual(pixels), "Arrow ignores ring transparency");
                continue;
            }
            int centre = middle * size + middle;
            Check((uint)pixels[centre] == 0xffff165b, "Solid hotspot");
            Check(pixels[centre - size / 4] == 0, "Clear gap between dot and ring");
            // The top quarter contains the layered strokes but no part of the dot.
            int alpha = pixels.Take(size * (size / 4)).Max(p => p >>> 24);
            int expected = (int)Math.Round(255 * (100 - transparency) / 100.0);
            Check(Math.Abs(alpha - expected) <= 1, $"Ring {size}px {transparency}%: alpha {alpha}");
        }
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
            CheckTransparency(glyph, style);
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
        Console.WriteLine("Remote pointer modes, ring transparency, solid dot, mixed DPI and mirrored hotspots OK");
    }
}
