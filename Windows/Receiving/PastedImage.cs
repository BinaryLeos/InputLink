using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace InputLink;

// Tracks one Ctrl+V on the current editor. No second paste, file reads,
// selection by position or searching for a similar-looking attachment.
internal sealed class PastedImage
{
    internal readonly record struct Pin(string Button, string Child);
    private readonly HashSet<Pin> before;
    private readonly string ticket, scope;
    private readonly long deadline;
    private readonly Sample sample;
    private Pin? added;
    internal ImageSourceProof Proof { get; }

    private PastedImage(string ticket, string scope, Pin[] before, ImageSourceProof proof, Sample sample, long now)
    {
        this.ticket = ticket;
        this.scope = scope;
        this.before = [.. before];
        Proof = proof;
        this.sample = sample;
        deadline = now + 8_000;
    }

    internal static PastedImage? Start(string ticket, string scope, Pin[] before, Pin[]? after,
        ImageSourceProof proof, Sample sample, long now)
    {
        if (before.Length >= 8 || !Valid(before)) return null;
        var paste = new PastedImage(ticket, scope, before, proof, sample, now);
        return after == null || paste.Check(after, complete: true) ? paste : null;
    }

    private static bool Valid(Pin[] pins) => pins.All(p => p.Button.Length > 0 && p.Child.Length > 0) &&
        pins.Select(p => p.Button).Distinct().Count() == pins.Length &&
        pins.Select(p => p.Child).Distinct().Count() == pins.Length;

    private bool Check(Pin[] pins, bool complete)
    {
        if (!Valid(pins) || complete && !before.IsSubsetOf(pins)) return false;
        foreach (var pin in pins)
        {
            if (before.Contains(pin)) continue;
            if (before.Any(p => p.Button == pin.Button || p.Child == pin.Child) ||
                added is { } expected && expected != pin) return false;
            added = pin;
        }
        return true;
    }

    // true consumes this attempt (success or permanent conflict). A delayed
    // paint may retry a read, but can never choose a different button.
    internal bool Observe(string currentTicket, string currentScope, DraftImages.Tile[] tiles,
        bool complete, long now, out DraftImages.Tile? confirmed)
    {
        confirmed = null;
        if (now >= deadline || currentTicket != ticket || currentScope != scope ||
            !Check(tiles.Select(t => new Pin(t.Key, t.ChildKey)).ToArray(), complete)) return true;
        if (!complete || added == null) return false;
        var tile = tiles.SingleOrDefault(t => t.Key == added.Value.Button);
        if (tile == null) return true;
        if (tile.RenderId == null || tile.Pixels == null || !sample.Consistent(tile.Data)) return false;
        confirmed = tile;
        return true;
    }

    // A missing paste followed by a different manual insert must not obtain
    // the sender's photo. Use only a veto against the one new UIA object.
    // Allow a square center crop or the fitted image in a square button.
    internal sealed class Sample(BitmapSource image)
    {
        private const int Side = 16;
        private readonly double ratio = (double)image.PixelWidth / image.PixelHeight;
        private readonly byte[] cover = Grid(image, 1);
        private readonly byte[] fit = Grid(image, (double)image.PixelWidth / image.PixelHeight);

        private static byte[] Grid(BitmapSource source, double ratio)
        {
            int w = source.PixelWidth, h = source.PixelHeight;
            int width = Math.Clamp((int)Math.Round(h * ratio), 1, w);
            int height = Math.Clamp((int)Math.Round(w / ratio), 1, h);
            var crop = new CroppedBitmap(source, new Int32Rect((w - width) / 2, (h - height) / 2, width, height));
            var small = new TransformedBitmap(crop, new ScaleTransform((double)Side / width, (double)Side / height));
            var buffer = new byte[Side * Side * 4];
            new FormatConvertedBitmap(small, PixelFormats.Pbgra32, null, 0).CopyPixels(buffer, Side * 4, 0);
            return buffer;
        }

        private static bool Consistent(byte[] original, byte[] thumb)
        {
            int error = 0, channels = 0;
            // Omit the rounded corners, border and remove button.
            for (int y = 2; y < Side - 2; y++)
            for (int x = 2; x < Side - 2; x++)
            {
                int offset = 4 * (y * Side + x);
                if (original[offset + 3] < 248) continue;
                for (int c = offset; c < offset + 3; c++)
                {
                    int delta = original[c] - thumb[c];
                    error += delta * delta;
                    channels++;
                }
            }
            return channels >= 96 && error <= channels * 26 * 26;
        }

        internal bool Consistent(byte[] bytes)
        {
            try
            {
                return DraftPhoto.Decode(bytes, preview: true) is { } thumb &&
                    (Consistent(cover, Grid(thumb, 1)) || Consistent(fit, Grid(thumb, ratio)));
            }
            catch (Exception ex) when (ex is IOException or FormatException or ArgumentException or
                InvalidOperationException or NotSupportedException or COMException or OverflowException) { return false; }
        }
    }
}
