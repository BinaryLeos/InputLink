using System.Text.Json;
using InputLink;
using Tile = InputLink.DraftImages.Tile;
using Cache = InputLink.DraftImages.PinnedCache;

internal static class DeletionChecks
{
    private static Cache Fresh() => Cache.Negotiate(JsonSerializer.SerializeToElement(
        new { type = "ready", lease = "L", pinnedCache = true, sourceCache = true }), true, true)!;
    private static Tile Photo(int button, int content) =>
        new(-1, [(byte)content], $"p{button}", true, true, $"rgb{content}")
        { ChildKey = $"image{button}", RenderId = $"{button:x16}{content:x16}" };
    private static readonly TargetInfo Editor = new("test", "text", true, new("", 0, 0), Chat: true);
    private static JsonElement[] Strip(Cache cache, Tile[] images, bool partial = false,
        Dictionary<string, DraftImages.Raster>? captures = null) =>
        JsonSerializer.SerializeToElement(DraftImages.Frame(new("L", "T", "E", 0, "scope"), Editor,
            images, true, cache, _ => "", out _, partial, captures: captures)).GetProperty("images").EnumerateArray().ToArray();

    private static void Check(bool test, string name)
    {
        if (!test) throw new InvalidOperationException("Deletion: " + name);
    }

    internal static void Run()
    {
        for (int count = 2; count <= 8; count++)
        for (int deleted = 0; deleted < count; deleted++)
        foreach (bool byIndex in new[] { true, false })
        {
            var cache = Fresh();
            var old = Enumerable.Range(0, count).Select(i => Photo(i, i)).ToArray();
            var composer = cache.Composer(Editor.Key);
            foreach (var tile in old)
                cache.Bind(composer, tile, new(Guid.NewGuid().ToString(), new string('a', 64)), () => true);
            var before = Strip(cache, old);
            var after = old.Where((_, i) => i != deleted).Select((t, i) =>
                byIndex ? Photo(i, t.Data[0]) : t).ToArray();
            if (!byIndex) cache.Removed(composer, old[deleted]);
            Strip(cache, [], true);
            Strip(cache, after, true);
            var actual = Strip(cache, after);
            var repeat = Strip(cache, after);
            for (int i = 0; i < after.Length; i++)
            {
                int j = i < deleted ? i : i + 1;
                foreach (var key in new[] { "slotId", "renderId", "transfer", "contentSha256" })
                    Check(before[j].Str(key).Length > 0 && before[j].Str(key) == actual[i].Str(key) &&
                        actual[i].Str(key) == repeat[i].Str(key), $"keep {key}, {count}/{deleted}/{i}");
                Check(actual[i].Str("imageId") == after[i].Id("T"), "only the live action");
            }
            var later = Strip(cache, old);
            Check(later[deleted].Str("renderId") != before[deleted].Str("renderId") &&
                later[deleted].Str("transfer") != before[deleted].Str("transfer"), "no resurrection");
            for (int i = 0; i < count; i++)
                if (i != deleted)
                    Check(later[i].Str("renderId") == before[i].Str("renderId") &&
                        later[i].Str("transfer") == before[i].Str("transfer"), "keep survivors on reinsertion");
        }
        var duplicate = Fresh();
        var a = Photo(0, 1);
        var b = Photo(1, 1);
        duplicate.Bind(duplicate.Composer(Editor.Key), a,
            new(Guid.NewGuid().ToString(), new string('b', 64)), () => true);
        var original = Strip(duplicate, [a,b]);
        var unknown = Strip(duplicate, [a])[0];
        Check(unknown.Str("transfer") == "" && unknown.Str("renderId") != original[0].Str("renderId"),
            "ambiguous indexed duplicate must not inherit the first original");
        Check(a.Id("T") != (a with { ChildKey = "replacement" }).Id("T"), "stale child action");
        var known = Fresh();
        var first = Strip(known, [a,b]);
        known.Removed(known.Composer(Editor.Key), b);
        Check(Strip(known, [a])[0].Str("renderId") == first[0].Str("renderId"), "confirmed duplicate removal");
        var unrelated = Fresh();
        var prior = Strip(unrelated, [a, Photo(1, 2)]);
        Check(Strip(unrelated, [Photo(3, 2)])[0].Str("slotId") != prior[1].Str("slotId"),
            "different button without evidence");
        Repaint();
        foreach (bool recycle in new[] { false, true })
        foreach (bool quick in new[] { false, true })
        foreach (bool changed in new[] { false, true })
            PhoneUploads(recycle, quick, changed);
        Console.WriteLine("Deletion, recycled UIA rows, duplicate ambiguity and hover transitions OK");
    }

    private static void PhoneUploads(bool recycle, bool quick, bool changed)
    {
        const int n = 118;
        var cache = Fresh();
        var composer = cache.Composer(Editor.Key);
        var captures = new Dictionary<string, DraftImages.Raster>();
        Tile Paint(int button, int image, int left, int variant = 0)
        {
            byte[] rgb = new byte[n * n * 3];
            new Random(713 + image).NextBytes(rgb);
            if (variant > 0)
                for (int i = 0; i < 360; i++) rgb[3 * ((14 + i / 33 * 3) * n + 14 + i % 33 * 2) + i % 3] ^= 1;
            if (variant == 2) rgb[3 * (50 * n + 50)] ^= 64;
            var sample = new DraftImages.Raster(n, n, rgb) { Left = left, Hover = false };
            var tile = new Tile(-1, [(byte)image], $"p{button}", true, true, $"pixel{image}-{variant}")
                { ChildKey = $"image{button}" };
            captures[tile.Key] = sample;
            return tile with { RenderId = cache.Render(composer, tile.Key, tile.ChildKey, sample,
                () => true, display: tile) };
        }
        var images = new List<Tile>();
        JsonElement[] before = [];
        for (int i = 0; i < 3; i++)
        {
            if (i == 2)
            {
                // The phone opens its own uploads without a desktop viewer.
                // Both per-control samples may already be placeholders.
                Paint(i, 9, 384);
                Paint(i, 10, 384);
            }
            var tile = Paint(i, i, 128 * (i + 1));
            cache.Bind(composer, tile, new(Guid.NewGuid().ToString(), new string((char)('a' + i), 64)),
                () => true, captures[tile.Key]);
            images.Add(tile);
            before = Strip(cache, images.ToArray(), quick && i == 2, captures);
            Check(before.All(x => x.Str("transfer") != ""), "all phone originals initially available");
        }
        // No borrowed sample may be zeroed by ordinary render eviction.
        for (int i = 0; i < 18; i++) Paint(i + 10, i, 500);
        cache.Removed(composer, images[1]);
        images[0] = Paint(0, 0, 128);
        Tile c = Paint(recycle ? 1 : 2, 2, 256, changed ? 2 : 1);
        Strip(cache, [images[0], c], true, captures);
        var after = Strip(cache, [images[0], c], false, captures);
        Check(after[0].Str("transfer") == before[0].Str("transfer"), "first phone original unaffected");
        if (changed)
        {
            Check(after[1].Str("transfer") == "", "never show original for another image");
            if (!recycle)
            {
                var restored = Paint(2, 2, 256);
                Check(Strip(cache, [images[0], restored])[1].Str("transfer") == before[2].Str("transfer"),
                    "exact return after interrupted repaint");
            }
            return;
        }
        foreach (string key in new[] { "slotId", "renderId", "transfer", "contentSha256" })
            Check(after[1].Str(key) == before[2].Str(key), $"phone C {key}, recycled={recycle}, quick={quick}");
        Check(after[1].Str("imageId") != before[2].Str("imageId"), "new action after phone removal");
        var again = Paint(recycle ? 1 : 2, 2, 256);
        Check(Strip(cache, [images[0], again])[1].Str("transfer") == before[2].Str("transfer"),
            "reopening the third phone image");
        cache.ClearRenders();
        Check(Strip(cache, [images[0], again]).All(t => t.Str("transfer") == ""), "pause forgets upload proofs");
    }

    private static void Repaint()
    {
        const int n = 118;
        byte[] src = new byte[n*n*3];
        new Random(42).NextBytes(src);
        byte[] dim = src.Select(v => (byte)(v * .95 + 1)).ToArray();
        var plain = new DraftImages.Raster(n, n, src) { Left = 305, Hover = false };
        var hover = new DraftImages.Raster(n, n, dim) { Left = 175, Hover = true };
        Check(!plain.Repaint(hover) && plain.Moved(hover) && hover.Moved(plain), "hover follows pointer");
        Check(!plain.Moved(new(n,n,dim) { Left = 175, Hover = false }), "no measured hover");
        int center = 3 * (n + 1) * (n / 2);
        dim[center] ^= 127;
        Check(!plain.Moved(hover), "changed interior");
        var pixels = src.ToArray();
        for (int i = 0; i < 251; i++)
        {
            int channel = 3 * ((1 + i*61 % 116)*n + 1 + i*41 % 115) + i%3;
            pixels[channel] ^= 1;
        }
        var shift = new DraftImages.Raster(n, n, pixels) { Left = 175, Hover = false };
        Check(plain.Moved(shift) && !plain.Repaint(shift), "moved rounding only");
        pixels[center] ^= 127;
        Check(!plain.Moved(shift), "different picture on a moved button");
        byte[] edge = src.ToArray();
        for (int i = 0; i < 14; i++)
        {
            int pos = center + n*3*i;
            for (int c = 0; c < 3; c++) edge[pos+c] = (byte)(src[pos+c] = 120);
            for (int c = 0; c < 3; c++) edge[pos+c]++;
        }
        for (int i = 0; i < 3; i++) edge[(n + 2) * 3 + i] ^= 32;
        Check(plain.Moved(new(n,n,edge) { Left = 175 }) && !plain.Moved(new(n,n,edge) { Left = 305 }),
            "shifted vertical edge plus antialiasing in the outer rim");

        // Two ordinary paints already filled the reference set. The later
        // hover now resembles both of them. Only one actually opened in HD.
        var cache = Fresh();
        var composer = cache.Composer(Editor.Key);
        var tile = Photo(1, 3);
        DraftImages.Raster Paint(byte[] data, int left = 305, bool over = false) =>
            new(n,n,data.ToArray()) { Left = left, Hover = over };
        string? Identify(DraftImages.Raster sample, bool remember = true) =>
            cache.Render(composer, tile.Key, tile.ChildKey, sample, () => true, remember, tile);
        var first = Identify(Paint(src));
        var second = Identify(Paint(edge));
        Check(first != null && second != null && first != second, "two incidental paints");
        var overlay = edge.Select(v => (byte)(v * .95 + 1)).ToArray();
        var moved = Paint(overlay, 175, true);
        Check(Identify(moved) != second, "hover without proof");
        cache.Viewed(composer, tile with { RenderId = second }, Paint(edge), () => true);
        Check(Identify(moved) == second && Identify(Paint(src)) == second, "HD anchor wins over incidental paints");
        Check(Identify(moved, false) == null, "HD anchor cannot authorize actions");
        overlay[center] ^= 127;
        Check(Identify(Paint(overlay, 175, true)) != second, "changed picture after HD");
        cache.Removed(composer, tile);
        Check(Identify(moved) != second, "forget removed HD reference");
        cache.ClearRenders();
        Check(Identify(Paint(edge)) != second, "reset on pause");

        // A verified photo changes paint just before (or after) its
        // container is recycled. No stable frame of the original paint
        // is guaranteed to arrive between these events.
        foreach (bool insert in new[] { false, true })
        foreach (bool before in new[] { false, true })
        {
            cache = Fresh();
            composer = cache.Composer(Editor.Key);
            int at = insert ? 0 : 1;
            tile = Photo(at, 3);
            tile = tile with { RenderId = Identify(Paint(src)) };
            var extra = Photo(0, 9);
            var stable = Strip(cache, insert ? [tile] : [extra, tile])[at];
            cache.Viewed(composer, tile, Paint(src), () => true);
            if (before)
            {
                var tinted = tile with { Pixels = "redrawn", RenderId = Identify(Paint(edge)) };
                Check(tinted.RenderId == tile.RenderId, "verified paint before move");
                Strip(cache, insert ? [tinted] : [extra, tinted]);
                Strip(cache, insert ? [tile] : [extra, tile], true);
            }
            at = 1 - at;
            tile = Photo(at, 3);
            tile = tile with { RenderId = Identify(Paint(src)) };
            var shifted = Strip(cache, insert ? [extra, tile] : [tile])[at];
            Check(shifted.Str("renderId") == stable.Str("renderId") &&
                shifted.Str("slotId") == stable.Str("slotId"), "verified exact digest on move");
            Check(Identify(Paint(edge)) == tile.RenderId, "verified reference follows original");
        }
    }
}
