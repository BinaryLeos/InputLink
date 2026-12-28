using InputLink;

// The real Windows software MFT, synthetic pixels only. No display or socket.
internal static class DesktopEncoderChecks
{
    internal static void Run()
    {
        byte[] nv12 = new byte[6];
        DesktopEncoder.ConvertPixels([0, 0, 0, 255, 255, 255, 255, 0, 0, 0, 255, 0, 255, 0, 0, 255], 2, 2, nv12);
        Check(nv12.SequenceEqual(new byte[] { 16, 235, 82, 41, 146, 151 }), "Top-down BGRA, limited Y and averaged UV");
        Expect<ArgumentOutOfRangeException>(() => new DesktopEncoder(641, 360, 800000));
        Expect<ArgumentOutOfRangeException>(() => new DesktopEncoder(640, 361, 800000));
        Expect<ArgumentOutOfRangeException>(() => new DesktopEncoder(640, 360, 0));
        foreach (var (w, h) in new[] { (960, 540), (960, 600), (640, 360), (640, 400), (540, 960), (960, 402), (960, 540) })
            CheckStream(w, h);
        Console.WriteLine("Synthetic H.264 NV12, Annex B, IDR, portrait, ultrawide and stream recreation OK");
    }

    private static void CheckStream(int width, int height)
    {
        using var encoder = new DesktopEncoder(width, height, width == 640 ? 800_000 : 1_800_000);
        var bgra = new byte[width * height * 4];
        Expect<ArgumentException>(() => encoder.Encode(bgra.AsSpan(1).ToArray()));
        int received = 0, refreshes = 0;
        for (int input = 0; input < 35; ++input)
        {
            // A moving red strip. Let the encoder produce multi-slice pictures.
            for (int y = 0; y < height; ++y)
            {
                int start = y * width * 4;
                bgra[start + input * 8 + 2] = 255;
                bgra[start + input * 8 + 6] = 255;
            }
            var unit = encoder.Encode(bgra);
            if (unit == null) continue;
            var types = new List<int>();
            for (int i = 3; i < unit.Length; ++i)
                if (unit[i - 1] == 1 && unit[i - 2] == 0 && unit[i - 3] == 0) types.Add(unit[i] & 31);
            Check(types.Count(t => t == 9) <= 1 && (types.Contains(1) ^ types.Contains(5)), "Single Annex B access unit");
            if (received++ == 0)
                Check(types.IndexOf(7) >= 0 && types.IndexOf(7) < types.IndexOf(8) &&
                    types.IndexOf(8) < types.IndexOf(5), "Restart begins with SPS, PPS and IDR");
            if (types.Contains(5)) ++refreshes;
        }
        Check(received >= 33 && refreshes >= 2, "Low delay and periodic keyframes");
        encoder.Dispose();
        Expect<ObjectDisposedException>(() => encoder.Encode(bgra));
    }

    private static void Expect<T>(Action test) where T : Exception
    {
        try { test(); }
        catch (T) { return; }
        throw new InvalidOperationException($"Missing {typeof(T).Name}.");
    }

    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }
}
