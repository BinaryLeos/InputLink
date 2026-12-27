using System.Numerics;
using System.Runtime.InteropServices;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using static System.Buffers.Binary.BinaryPrimitives;

namespace InputLink;

// The caller proves provenance and supplies an already-open local stream.
// Never resolve a path, URI, embedded profile, or shell/third-party file type.
internal static class DraftPhoto
{
    private const int MaxFile = 32 * 1024 * 1024;
    private const int Grid = 20;

    internal static byte[]? Match(Stream file, byte[] thumbnail)
    {
        if (!file.CanRead || !file.CanSeek || thumbnail.Length is 0 or > 131072) return null;
        try
        {
            long length = file.Length;
            if (length is <= 0 or > MaxFile || Decode(thumbnail, preview: true) is not { } small) return null;
            file.Position = 0;
            byte[] bytes = new byte[(int)length];
            try
            {
                file.ReadExactly(bytes);
                if (file.Length != length || Decode(bytes, preview: false) is not { } source || !Similar(source, small))
                    return null;
                return VisibleTile.Encode(source, detail: true);
            }
            finally { Array.Clear(bytes); }
        }
        catch (Exception ex) when (ex is IOException or FormatException or ArgumentException or
            InvalidOperationException or NotSupportedException or COMException or OverflowException or UnauthorizedAccessException)
        { return null; }
    }

    internal static BitmapSource? Decode(byte[] bytes, bool preview, int pixelLimit = 32_000_000)
    {
        ReadOnlySpan<byte> data = bytes;
        int w, h;
        bool png = !preview && data.Length >= 33 && data[..16].SequenceEqual(
            new byte[] { 137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82 });
        bool bmp = !preview && data.Length >= 54 && data.StartsWith("BM"u8);
        if (png)
        {
            w = ReadInt32BigEndian(data[16..]);
            h = ReadInt32BigEndian(data[20..]);
            if (data[24] > 8 || !SinglePng(data[33..])) return null;
        }
        else if (bmp)
        {
            // Packed RGB only. Never ask a codec to open a linked V5 color profile.
            int header = ReadInt32LittleEndian(data[14..]);
            int offset = ReadInt32LittleEndian(data[10..]);
            int bits = ReadUInt16LittleEndian(data[28..]);
            if (header is not (40 or 108 or 124) || offset < header + 14 || offset > data.Length ||
                bits is not (24 or 32) || ReadUInt16LittleEndian(data[26..]) != 1 ||
                ReadInt32LittleEndian(data[30..]) is not (0 or 3) ||
                header >= 108 && ReadUInt32LittleEndian(data[70..]) is 0x4C494E4B or 0x4D424544 ||
                header == 124 && ReadUInt64LittleEndian(data[126..]) != 0) return null;
            w = ReadInt32LittleEndian(data[18..]);
            h = Math.Abs(ReadInt32LittleEndian(data[22..]));
            if (w is <= 0 or > 65535 || ((w * (bits / 8) + 3) & ~3) * (long)h > data.Length - offset) return null;
        }
        else if (!JpegSize(data, out w, out h)) return null;
        int edge = preview ? 512 : 65535;
        if (w < 12 || h < 12 || w > edge || h > edge || (long)w * h > Math.Min(pixelLimit, 32_000_000)) return null;
        using var stream = new MemoryStream(bytes, writable: false);
        const BitmapCreateOptions options = BitmapCreateOptions.IgnoreColorProfile | BitmapCreateOptions.PreservePixelFormat;
        BitmapDecoder decoder = png ? new PngBitmapDecoder(stream, options, BitmapCacheOption.OnLoad)
            : bmp ? new BmpBitmapDecoder(stream, options, BitmapCacheOption.OnLoad)
            : new JpegBitmapDecoder(stream, options, BitmapCacheOption.OnLoad);
        if (decoder.Frames.Count != 1 || decoder.Frames[0].PixelWidth != w || decoder.Frames[0].PixelHeight != h)
            return null;
        // A new pixel surface discards source metadata. Premultiplication also
        // prevents fully transparent pixels from leaking invisible RGB values.
        return new FormatConvertedBitmap(decoder.Frames[0], PixelFormats.Pbgra32, null, 0);
    }

    private static bool SinglePng(ReadOnlySpan<byte> rest)
    {
        for (int chunks = 0; chunks < 8192 && rest.Length >= 12; chunks++)
        {
            int count = ReadInt32BigEndian(rest);
            if (count < 0 || count > rest.Length - 12) return false;
            var tag = rest.Slice(4, 4);
            if (tag.SequenceEqual("IEND"u8)) return count == 0;
            if (tag.SequenceEqual("IHDR"u8) || tag.SequenceEqual("acTL"u8) || tag.SequenceEqual("fcTL"u8) ||
                tag.SequenceEqual("fdAT"u8) || tag.SequenceEqual("iCCP"u8) || tag.SequenceEqual("zTXt"u8) ||
                tag.SequenceEqual("iTXt"u8)) return false;
            rest = rest[(12 + count)..];
        }
        return false;
    }

    private static bool JpegSize(ReadOnlySpan<byte> data, out int w, out int h)
    {
        w = h = 0;
        if (data.Length < 4 || ReadUInt16BigEndian(data) != 0xffd8) return false;
        data = data[2..];
        for (int i = 0; i < 2048 && data.Length >= 4 && data[0] == 0xff; i++)
        {
            if (data[1] == 0xff) { data = data[1..]; continue; }
            int size = ReadUInt16BigEndian(data[2..]);
            if (size < 2 || size > data.Length - 2) return false;
            if (data[1] is 0xc0 or 0xc1 or 0xc2)
            {
                if (size < 8 || data[4] != 8) return false;
                w = ReadUInt16BigEndian(data[7..]);
                h = ReadUInt16BigEndian(data[5..]);
                return true;
            }
            if (data[1] is not (>= 0xe0 and <= 0xef or 0xdb or 0xc4 or 0xfe or 0xdd)) return false;
            data = data[(2 + size)..];
        }
        return false;
    }

    // Summed-area table for bounded, resolution-independent average colors.
    private sealed class Samples
    {
        private readonly int width, height;
        private readonly Vector3[] sums;

        internal Samples(BitmapSource source)
        {
            double scale = Math.Min(1, 512.0 / Math.Max(source.PixelWidth, source.PixelHeight));
            if (scale < 1) source = new TransformedBitmap(source, new ScaleTransform(scale, scale));
            width = source.PixelWidth;
            height = source.PixelHeight;
            byte[] pixels = new byte[width * height * 4];
            source.CopyPixels(pixels, width * 4, 0);
            sums = new Vector3[(width + 1) * (height + 1)];
            int p = 0;
            for (int y = 1; y <= height; y++)
            {
                Vector3 row = default;
                for (int x = 1; x <= width; x++, p += 4)
                {
                    int white = 255 - pixels[p + 3];
                    row += new Vector3(pixels[p] + white, pixels[p + 1] + white, pixels[p + 2] + white);
                    int i = y * (width + 1) + x;
                    sums[i] = sums[i - width - 1] + row;
                }
            }
            Array.Clear(pixels);
        }

        internal Vector3 Mean(double x, double y, double dx, double dy)
        {
            int left = Math.Clamp((int)Math.Round(x * width), 0, width - 1);
            int top = Math.Clamp((int)Math.Round(y * height), 0, height - 1);
            int right = Math.Clamp((int)Math.Round((x + dx) * width), left + 1, width);
            int bottom = Math.Clamp((int)Math.Round((y + dy) * height), top + 1, height);
            int a = top * (width + 1), b = bottom * (width + 1);
            return (sums[b + right] - sums[a + right] - sums[b + left] + sums[a + left])
                / ((bottom - top) * (right - left));
        }
    }

    private static bool Similar(BitmapSource source, BitmapSource preview)
    {
        var photo = new Samples(source);
        var thumb = new Samples(preview);
        Vector3[] cells = new Vector3[Grid * Grid];
        const double step = 1.0 / Grid;
        for (int y = 0; y < Grid; y++)
            for (int x = 0; x < Grid; x++)
                cells[y * Grid + x] = thumb.Mean(x * step, y * step, step, step);

        // Qt exposes both horizontal edges. Test only small symmetric padding
        // or insets. Vertical scrolling can clip either end of the same image.
        double ratio = (double)source.PixelHeight / source.PixelWidth * preview.PixelWidth / preview.PixelHeight;
        foreach (double side in new[] { -2.0 / preview.PixelWidth, 0, -.01, -.025, -.04, -.06, .015, .03, .055, .08 })
        {
            double width = 1 - 2 * side, height = ratio * width;
            if (height is < .32 or > 3.5) continue;
            double low = Math.Min(0, 1 - height) - .04, high = Math.Max(0, 1 - height) + .04;
            for (double top = low; top <= high; top += Math.Min(1, height) / 160)
            {
                Vector3 sum = default;
                double error = 0, power = 0;
                int count = 0, bad = 0;
                for (int i = 0; i < cells.Length && bad <= 3; i++)
                {
                    double x = (i % Grid * step - side) / width, y = (i / Grid * step - top) / height;
                    Vector3 cell = cells[i];
                    // Outside the source rectangle, only plain white padding is plausible.
                    if (x < 0 || y < 0 || x + step / width > 1 || y + step / height > 1)
                    {
                        // A boundary cell can straddle both the picture and its margin.
                        if ((x + step / width <= 0 || y + step / height <= 0 || x >= 1 || y >= 1) &&
                            Vector3.DistanceSquared(cell, new Vector3(255)) > 3 * 32 * 32) bad++;
                        continue;
                    }
                    double difference = Vector3.DistanceSquared(cell, photo.Mean(x, y, step / width, step / height));
                    if (difference > 3 * 65 * 65) bad++;
                    error += difference;
                    sum += cell;
                    power += cell.LengthSquared();
                    count++;
                }
                if (bad > 3 || count < 120) continue;
                double variation = power - sum.LengthSquared() / count;
                // Reject featureless crops. Require absolute color agreement
                // as well as a close match relative to the visible contrast.
                if (variation > count * 3 * 36 && error < variation * .13 && error < count * 3 * 18 * 18)
                    return true;
            }
        }
        return false;
    }
}
