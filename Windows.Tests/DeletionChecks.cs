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
    private static JsonElement[] Strip(Cache cache, Tile[] images, bool partial = false) =>
        JsonSerializer.SerializeToElement(DraftImages.Frame(new("L", "T", "E", 0, "scope"), Editor,
            images, true, cache, _ => "", out _, partial)).GetProperty("images").EnumerateArray().ToArray();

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
        Console.WriteLine("Deletion, recycled UIA rows, duplicate ambiguity and hover transitions OK");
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
