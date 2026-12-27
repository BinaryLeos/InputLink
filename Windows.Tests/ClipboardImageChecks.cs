using InputLink;
using System.IO;
using System.Windows.Media;
using System.Windows.Media.Imaging;

internal static class ClipboardImageChecks
{
    private static void Check(bool ok, string name)
    {
        if (!ok) throw new InvalidOperationException("Clipboard image: " + name);
    }

    internal static void Run()
    {
        // No real clipboard, user file or input is touched by these tests.
        const int w = 72, h = 36;
        var pixels = new byte[w * h * 4];
        for (int i = 0; i < pixels.Length; i += 4)
        {
            pixels[i] = (byte)(120 + i / (4 * w));
            pixels[i + 1] = 240;
            pixels[i + 2] = (byte)(i / 4 % w);
            pixels[i + 3] = (byte)(i % 8 == 0 ? 255 : 0);
        }
        var raw = BitmapSource.Create(w, h, 96, 96, PixelFormats.Bgra32, null, pixels, 4 * w);
        byte[] Write(BitmapEncoder encoder, ushort orientation = 0)
        {
            using var stream = new MemoryStream();
            BitmapMetadata? meta = null;
            if (orientation > 0)
            {
                meta = new BitmapMetadata("jpg");
                meta.SetQuery("/app1/ifd/{ushort=274}", orientation);
            }
            encoder.Frames.Add(BitmapFrame.Create(raw, null, meta, null));
            encoder.Save(stream);
            return stream.ToArray();
        }
        byte[] png = Write(new PngBitmapEncoder());
        int calls = 0;
        byte[] result = ClipboardImage.Encode(png, _ => calls++)!;
        Check(calls == 1 && result != null, "one capture");
        var decoded = ClipboardImage.Decode(result!)!;
        Check(decoded.PixelWidth == w && decoded.PixelHeight == h, "dimensions");
        var roundTrip = new byte[pixels.Length];
        decoded.CopyPixels(roundTrip, w * 4, 0);
        Check(roundTrip.Take(4).SequenceEqual(pixels.Take(4)) &&
            roundTrip.Skip(4).Take(4).All(p => p == 0), "alpha, visible pixels and hidden RGB");
        var dib = ClipboardImage.Dib(decoded);
        Check(dib.Length == 40 + roundTrip.Length && BitConverter.ToInt32(dib) == 40 &&
            BitConverter.ToInt32(dib, 4) == w && BitConverter.ToInt32(dib, 8) == h &&
            BitConverter.ToInt16(dib, 14) == 32, "DIB size and format");
        for (int y = 0; y < h; y++)
            Check(dib.AsSpan(40 + (h - 1 - y) * w * 4, w * 4)
                .SequenceEqual(roundTrip.AsSpan(y * w * 4, w * 4)), "bottom-up row");
        foreach (ushort orientation in new ushort[] { 0, 1, 2, 3, 4, 5, 6, 7, 8 })
        {
            var jpeg = Write(new JpegBitmapEncoder(), orientation);
            var output = ClipboardImage.Encode(jpeg);
            Check(output is { Length: > 8 } && output[0] == 137, "JPEG as PNG");
            var photo = ClipboardImage.Decode(output!)!;
            Check(photo.PixelWidth == (orientation < 5 ? w : h) &&
                photo.PixelHeight == (orientation < 5 ? h : w), "EXIF " + orientation);
        }
        Check(ClipboardImage.Encode(Write(new BmpBitmapEncoder())) == null, "not a photo format");
        Check(ClipboardImage.Encode(png[..24]) == null && ClipboardImage.Encode([0xff, 0xd8]) == null,
            "truncated data");
        var huge = png.ToArray();
        huge[16] = 1;
        Check(ClipboardImage.Encode(huge) == null, "oversized dimensions");
        Check(ClipboardFile.TryPasteImage(0, png, () => false) == false, "no paste on focus loss");
        Check(ClipboardFile.TryPasteImage(0, [], () => true) == null, "safe fallback before Ctrl+V");
        Console.WriteLine("Clipboard image formats, transparency, metadata, bounds and focus checks OK");
    }
}
