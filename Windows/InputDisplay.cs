using System.Globalization;
using System.Windows.Controls;
using System.Windows.Media;

namespace InputLink;

internal static class InputDisplay
{
    public static void Apply(TextBox box, FontFamily normal, Preferences prefs, double? dpi = null)
    {
        box.FontSize = prefs.Size;
        if (prefs.LineSpacingPercent == Preferences.DefaultLineSpacing)
        {
            box.FontFamily = normal;
            return;
        }
        // TextBox uses the font's line spacing for position lookups even when
        // TextBlock.LineHeight changes the drawn lines. Keep both metrics in sync.
        // Display mode also hints line heights per size and DPI. Measure a fixed
        // sample so a small increase never shortens the original line.
        var metrics = new FormattedText("A", CultureInfo.CurrentUICulture, box.FlowDirection,
            new Typeface(normal, box.FontStyle, box.FontWeight, box.FontStretch), prefs.Size,
            Brushes.Black, null, TextOptions.GetTextFormattingMode(box), dpi ?? VisualTreeHelper.GetDpi(box).PixelsPerDip);
        box.FontFamily = new FontFamily
        {
            Baseline = metrics.Baseline / prefs.Size,
            LineSpacing = metrics.Height * prefs.LineSpacingPercent / (100.0 * prefs.Size),
            FamilyMaps = { new FontFamilyMap { Target = normal.Source } }
        };
    }
}
