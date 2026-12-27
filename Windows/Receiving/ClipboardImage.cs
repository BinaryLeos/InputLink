using System.Runtime.InteropServices;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using static System.Buffers.Binary.BinaryPrimitives;

namespace InputLink;

// Give a Chromium composer pixels it can own, never a link to a temporary
// InputLink file. Files, animated formats and unsupported sizes keep the
// existing attachment path. Neither source bitmaps nor metadata go on disk.
internal static class ClipboardImage
{
    private const int MaxPixels = 16_777_216;

    internal static BitmapSource? Decode(byte[] bytes)
    {
        if (bytes.Length is < 12 or > ReceivedFile.Max ||
            !(bytes[0] == 0xff && bytes[1] == 0xd8 || bytes[0] == 137 && bytes[1] == 80)) return null;
        try
        {
            ushort orientation = 1;
            var input = bytes[0] == 137 ? ClipboardPng.Pixels(bytes, out orientation) : bytes;
            if (input == null || DraftPhoto.Decode(input, preview: false, pixelLimit: MaxPixels)
                is not FormatConvertedBitmap source) return null;
            // Apply orientation before flattening the image into a metadata-free PNG.
            if (bytes[0] == 0xff && source.Source is BitmapFrame frame &&
                frame.Metadata is BitmapMetadata metadata &&
                metadata.GetQuery("/app1/ifd/{ushort=274}") is ushort jpegOrientation)
                orientation = jpegOrientation;
            var transform = orientation switch
            {
                2 => new Matrix(-1, 0, 0, 1, 0, 0),
                3 => new Matrix(-1, 0, 0, -1, 0, 0),
                4 => new Matrix(1, 0, 0, -1, 0, 0),
                5 => new Matrix(0, 1, 1, 0, 0, 0),
                6 => new Matrix(0, 1, -1, 0, 0, 0),
                7 => new Matrix(0, -1, -1, 0, 0, 0),
                8 => new Matrix(0, -1, 1, 0, 0, 0),
                _ => Matrix.Identity
            };
            return transform.IsIdentity ? source : new TransformedBitmap(source, new MatrixTransform(transform));
        }
        catch (Exception ex) when (InvalidImage(ex)) { return null; }
    }

    private static bool InvalidImage(Exception ex) => ex is IOException or FormatException or ArgumentException
        or InvalidOperationException or NotSupportedException or COMException or OverflowException;

    // Chromium checks CF_DIB when enumerating image formats, even if the
    // reader prefers registered PNG. A DIB has no BITMAPFILEHEADER.
    internal static byte[] Dib(BitmapSource pixels)
    {
        int w = pixels.PixelWidth, h = pixels.PixelHeight, stride = checked(w * 4);
        byte[] dib = new byte[checked(40 + stride * h)];
        WriteInt32LittleEndian(dib, 40);
        WriteInt32LittleEndian(dib.AsSpan(4), w);
        WriteInt32LittleEndian(dib.AsSpan(8), h);
        WriteInt16LittleEndian(dib.AsSpan(12), 1);
        WriteInt16LittleEndian(dib.AsSpan(14), 32);
        WriteInt32LittleEndian(dib.AsSpan(20), dib.Length - 40);
        pixels.CopyPixels(dib, stride, 40);
        var tmp = new byte[stride];
        for (int y = 0; y < h / 2; y++)
        {
            var a = dib.AsSpan(40 + y * stride, stride);
            var b = dib.AsSpan(40 + (h - y - 1) * stride, stride);
            a.CopyTo(tmp);
            b.CopyTo(a);
            tmp.CopyTo(b);
        }
        Array.Clear(tmp);
        return dib;
    }

    internal static byte[]? Encode(byte[] bytes, Action<BitmapSource>? capture = null)
    {
        if (Decode(bytes) is not { } pixels) return null;
        try
        {
            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(pixels));
            using var buffer = new MemoryStream();
            encoder.Save(buffer);
            if (buffer.Length is <= 0 or > ReceivedFile.Max) return null;
            capture?.Invoke(pixels);
            return buffer.ToArray();
        }
        catch (Exception ex) when (InvalidImage(ex)) { return null; }
    }
}
