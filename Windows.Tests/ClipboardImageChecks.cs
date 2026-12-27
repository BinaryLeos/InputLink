using InputLink;
using System.IO;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using static System.Buffers.Binary.BinaryPrimitives;

internal static class ClipboardImageChecks
{
    private static byte[] Chunk(string tag, ReadOnlySpan<byte> value)
    {
        byte[] chunk = new byte[value.Length + 12];
        WriteInt32BigEndian(chunk, value.Length);
        System.Text.Encoding.ASCII.GetBytes(tag, chunk.AsSpan(4, 4));
        value.CopyTo(chunk.AsSpan(8));
        uint crc = uint.MaxValue;
        foreach (byte b in chunk.AsSpan(4, value.Length + 4))
        {
            crc ^= b;
            for (int i = 0; i < 8; i++) crc = (crc >> 1) ^ ((crc & 1) == 0 ? 0u : 0xedb88320u);
        }
        WriteUInt32BigEndian(chunk.AsSpan(chunk.Length - 4), ~crc);
        return chunk;
    }

    internal static byte[] WithMetadata(byte[] png, ushort orientation = 1)
    {
        byte[] exif = [73,73,42,0,8,0,0,0,1,0,18,1,3,0,1,0,0,0,0,0,0,0,0,0,0,0];
        WriteUInt16LittleEndian(exif.AsSpan(18), orientation);
        return [.. png[..33], .. Chunk("eXIf", exif),
            .. Chunk("iTXt", "note\0\0\0\0\0test-only"u8), .. png[33..], .. "trailer"u8];
    }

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
        var withText = WithMetadata(png);
        var copy = withText.ToArray();
        var cleaned = ClipboardImage.Encode(withText);
        Check(cleaned != null && withText.SequenceEqual(copy) && cleaned.AsSpan().IndexOf("test-only"u8) < 0
            && cleaned.AsSpan().IndexOf("trailer"u8) < 0, "annotated gallery PNG, original untouched");
        Check(ClipboardImage.Dib(ClipboardImage.Decode(cleaned!)!).SequenceEqual(dib), "preserve alpha and RGB");
        Check(ClipboardImage.Decode(WithMetadata(png, 6)) is { PixelWidth: h, PixelHeight: w }, "PNG orientation");
        foreach (var tag in new[] { "iTXt", "iCCP", "zTXt", "tEXt" })
            Check(ClipboardImage.Encode([.. png[..33], .. Chunk(tag, [1,2,3]), .. png[33..]]) != null,
                "ignore optional metadata without decompressing " + tag);
        foreach (var tag in new[] { "acTL", "fcTL", "fdAT", "IHDR", "ABCD" })
            Check(ClipboardImage.Encode([.. png[..33], .. Chunk(tag, [1]), .. png[33..]]) == null,
                "reject animation or unknown critical block " + tag);
        Check(ClipboardImage.Encode(withText[..^19]) == null, "missing end block");
        WriteInt32BigEndian(copy.AsSpan(33), int.MaxValue);
        Check(ClipboardImage.Encode(copy) == null, "metadata length overflow");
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
