using Raster = InputLink.DraftImages.Raster;

internal static class UploadTranslationChecks
{
    private const int N = 118;

    private static void Check(bool ok, string context)
    {
        if (!ok) throw new InvalidOperationException("Upload translation: " + context);
    }

    private static byte[] Texture(int w = N, int h = N, int seed = 74)
    {
        var random = new Random(seed);
        var bytes = new byte[w * h * 3];
        for (int i = 0; i < bytes.Length; i++) bytes[i] = (byte)random.Next(4, 251);
        return bytes;
    }

    private static byte[] Shift(byte[] source, int dx, int dy, int w = N, int h = N)
    {
        var result = Texture(w, h, 183);
        for (int y = 0; y < h; y++)
        for (int x = 0; x < w; x++)
        {
            if (x + dx < 0 || y + dy < 0 || x + dx >= w || y + dy >= h) continue;
            Array.Copy(source, (y * w + x) * 3, result, ((y + dy) * w + x + dx) * 3, 3);
        }
        return result;
    }

    private static void Scatter(byte[] pixels, int count)
    {
        for (int i = 0; i < count; i++)
            pixels[((8 + i / 34 * 3) * N + 8 + i % 34 * 3) * 3 + i % 3]++;
    }

    private static Raster Sample(byte[] data, int? left = 170, int w = N, int h = N) =>
        new(w, h, data) { Left = left, Hover = false };

    internal static void Run()
    {
        var source = Texture();
        var reference = Sample(source.ToArray(), 300);
        for (int dy = -1; dy <= 1; dy++)
        for (int dx = -1; dx <= 1; dx++)
        {
            if (dx == 0 && dy == 0) continue;
            var image = Shift(source, dx, dy);
            Scatter(image, 360);
            var moved = Sample(image);
            Check(!reference.Repaint(moved) && !reference.Moved(moved, verified: true) &&
                reference.UploadTranslation(moved), $"sparse ±1 with offset {dx},{dy}");
            Scatter(image, 360);
            Check(!reference.UploadTranslation(moved), "never drift from the original");
            var line = Shift(source, dx, dy);
            for (int y = 40; y < 54; y++)
            for (int c = 0; c < 3; c++) line[(y * N + 40) * 3 + c]++;
            Check(reference.UploadTranslation(Sample(line, 430)), "thin edge when sliding right");
        }

        var shifted = Shift(source, 1, -1);
        const int limit = (N - 8) * (N - 8) * 3 / 50;
        var maximum = shifted.ToArray();
        Scatter(maximum, limit);
        Check(reference.UploadTranslation(Sample(maximum)), "inclusive rounding budget");
        var excessive = shifted.ToArray();
        Scatter(excessive, limit + 1);
        Check(!reference.UploadTranslation(Sample(excessive)), "excessive rounding");
        var dense = shifted.ToArray();
        for (int y = 30; y < 33; y++)
        for (int x = 30; x < 33; x++) dense[(y * N + x) * 3]++;
        Check(!reference.UploadTranslation(Sample(dense)), "3x3 single-channel edit");
        var rim = shifted.ToArray();
        rim[2 * 3] += 2; // Source (1,1) is at (2,0). The final pass must check it.
        Check(!reference.UploadTranslation(Sample(rim)), "no ignored border");
        var shaded = Sample(shifted.Select(b => (byte)(b * .95 + 1)).ToArray());
        shaded.Hover = true;
        Check(!reference.UploadTranslation(shaded), "no compounded hover tolerance");
        Check(!reference.UploadTranslation(Sample(source)) &&
            !reference.UploadTranslation(Sample(Shift(source, 2, 0))) &&
            !reference.UploadTranslation(Sample(Texture(seed: 22))), "unchanged, too far, or replaced");
        Check(!reference.UploadTranslation(Sample(shifted, 300)) &&
            !reference.UploadTranslation(Sample(shifted, null)) &&
            !Sample(source, null).UploadTranslation(Sample(shifted)), "require measured movement");

        var flat = Enumerable.Repeat((byte)80, source.Length).ToArray();
        var stripes = source.Select((_, i) => (byte)(i / 3 % 2 == 0 ? 48 : 194)).ToArray();
        foreach (var ambiguous in new[] { flat, stripes })
            Check(!Sample(ambiguous, 300).UploadTranslation(Sample(Shift(ambiguous, 1, 1))),
                "unrelated padding must not disambiguate repeated content");

        foreach (var (w, h) in new[] { (64, 64), (384, 384), (128, 96), (63, 95), (95, 385) })
        {
            var bytes = Texture(w, h);
            var image = Sample(Shift(bytes, -1, 1, w, h), 170, w, h);
            Check(Sample(bytes, 300, w, h).UploadTranslation(image) == (w >= 64 && h <= 384),
                $"size {w}x{h}");
        }
        Check(!reference.UploadTranslation(Sample(shifted, w: N - 1)) &&
            !reference.UploadTranslation(Sample(shifted, h: N - 1)) &&
            !reference.UploadTranslation(Sample([1, 2, 3])), "mismatched or malformed capture");
        Console.WriteLine("Uploaded thumbnail alignment, rounding, ambiguity and drift checks OK");
    }
}
