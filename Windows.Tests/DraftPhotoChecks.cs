using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using InputLink;

internal static class DraftPhotoChecks
{
    private static BitmapSource Picture(bool other = false)
    {
        const int w = 640, h = 480;
        byte[] pixels = new byte[w * h * 3];
        int p = 0;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++)
            {
                pixels[p++] = (byte)((x / 75 + y / 120) % 2 == 0 ? 40 : 205);
                pixels[p++] = (byte)(other ? 255 - x / 3 : x / 3);
                pixels[p++] = (byte)(other ? 225 - y / 3 : 10 + y / 3);
            }
        return BitmapSource.Create(w, h, 144, 144, PixelFormats.Bgr24, null, pixels, w * 3);
    }

    private static byte[] Write(BitmapSource image, BitmapEncoder encoder)
    {
        using var stream = new MemoryStream();
        encoder.Frames.Add(BitmapFrame.Create(image));
        encoder.Save(stream);
        return stream.ToArray();
    }

    internal static void Run()
    {
        static void Require(bool value, string message)
        { if (!value) throw new InvalidOperationException("Draft photo: " + message); }
        static bool Match(byte[] data, byte[] thumb)
        {
            using var file = new MemoryStream(data);
            return DraftPhoto.Match(file, thumb) is { Length: > 0 and <= 1536 * 1024 };
        }
        var image = Picture();
        var small = new TransformedBitmap(image, new ScaleTransform(.25,.25));
        byte[] thumb = VisibleTile.Encode(new CroppedBitmap(small, new Int32Rect(2, 2, 156, 116)))!;
        var clipped = VisibleTile.Encode(new CroppedBitmap(small, new Int32Rect(2, 31, 156, 70)))!;
        var padded = Enumerable.Repeat((byte)255, 160 * 158 * 3).ToArray();
        small.CopyPixels(padded, 160 * 3, 160 * 3 * 38);
        var white = VisibleTile.Encode(BitmapSource.Create(160, 158, 96, 96, PixelFormats.Bgr24, null, padded, 160 * 3))!;
        var png = Write(image, new PngBitmapEncoder());
        Require(Match(png, thumb), "PNG inset");
        Require(Match(Write(image, new JpegBitmapEncoder()), clipped), "JPEG clipped");
        Require(Match(Write(image, new BmpBitmapEncoder()), white), "BMP with padding");
        Require(!Match(Write(Picture(true), new PngBitmapEncoder()), thumb), "wrong photo");
        var blank = BitmapSource.Create(80, 60, 96, 96, PixelFormats.Bgr24, null, new byte[80 * 60 * 3], 80 * 3);
        Require(!Match(Write(blank, new PngBitmapEncoder()), VisibleTile.Encode(blank)!), "unidentifiable crop");
        Require(!Match(png[..^32], thumb) && !Match(png, thumb[..8]), "truncation");
        System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(png.AsSpan(16), 10000);
        System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(png.AsSpan(20), 3201);
        Require(!Match(png, thumb), "oversize dimensions");
        Console.WriteLine("Inline photo content, crop, DPI, padding, mismatch and dimension checks OK");
    }
}
