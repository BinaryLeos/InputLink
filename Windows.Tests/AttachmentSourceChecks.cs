using System.IO;
using System.Security.Cryptography;
using System.Text.Json;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using InputLink;
using Tile = InputLink.DraftImages.Tile;

internal static class AttachmentSourceChecks
{
    private static void Check(bool ok, string context)
    {
        if (!ok) throw new InvalidOperationException("Source identity: " + context);
    }

    internal static byte[] Picture(int seed, bool jpeg = false)
    {
        byte[] pixels = new byte[160 * 96 * 3];
        new Random(seed).NextBytes(pixels);
        var bitmap = BitmapSource.Create(160, 96, 96, 96, PixelFormats.Bgr24, null, pixels, 480);
        BitmapEncoder encoder = jpeg ? new JpegBitmapEncoder { QualityLevel = 96 } : new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(bitmap));
        using var stream = new MemoryStream();
        encoder.Save(stream);
        return stream.ToArray();
    }
    internal static PinnedSource Expose(byte[] bytes, string format = "png")
    {
        var url = $"data:image/{format};base64," + Convert.ToBase64String(bytes);
        return PinnedSource.Parse(url[..Math.Min(10_000, url.Length)])!;
    }
    private static DraftImages.PinnedCache Cache() => DraftImages.PinnedCache.Negotiate(
        JsonSerializer.SerializeToElement(new { type = "ready", lease = "lease", pinnedCache = true,
            sourceCache = true, sourceIdentity = true }), true, true)!;

    internal static void Run()
    {
        var target = new TargetInfo("41/500/501/view/42.7/chat", "text", false, new("", 0, 0), true);
        var stamp = new DraftImages.Stamp("lease", Fields.Token(), Fields.Token(), 0, Fields.Token());
        var cache = Cache();
        var composer = cache.Composer(target.Key);
        var original = Picture(17, true);
        var png = ClipboardImage.Encode(original)!;
        string digest = Convert.ToHexStringLower(SHA256.HashData(original));
        Tile Row(string button, PinnedSource? source, byte visual = 11) =>
            new(-1, [visual, 2, 3, 4, 5], button, true, true)
            { BySource = true, ChildKey = button + "-image", Source = source };
        Tile Upload(string button)
        {
            var marker = Fields.Token();
            var tagged = PngMarker.Add(png, marker);
            var source = Expose(tagged);
            Check(PngMarker.Read(png) == null && source.Marker == marker && source.Complete == null &&
                ClipboardImage.Decode(tagged) is { PixelWidth: 160, PixelHeight: 96 }, "bounded marked PNG");
            var proof = new ImageSourceProof(Guid.NewGuid().ToString(), digest);
            cache.Register(composer, marker, PinnedSource.KeyForPng(tagged)!, proof);
            return Row(button, source);
        }
        JsonElement[] Frame(Tile[] rows, bool partial = false)
        {
            var result = JsonSerializer.SerializeToElement(DraftImages.Frame(stamp, target, rows, true, cache,
                _ => throw new Exception("Unexpected legacy lookup"), out _, partial));
            Check(result.Flag("sourceIdentity") && result.Str("composerId") == composer, "negotiation");
            Check(!result.GetRawText().Contains("data:image/") && rows.All(r => r.Source?.Marker is not { } marker ||
                !result.GetRawText().Contains(marker)), "source metadata never on wire");
            return result.GetProperty("images").EnumerateArray().ToArray();
        }
        string Id(JsonElement row) => row.Str("sourceId");
        var a = Upload("a"); var b = Upload("b"); var c = Upload("c");
        var abc = Frame([a,b,c]);
        var keys = abc.Select(Id).ToArray();
        Check(DraftViewer.RemovedBySource(keys, [keys[0], keys[2]], keys[1]) &&
              !DraftViewer.RemovedBySource(keys, [keys[2], keys[0]], keys[1]) &&
              !DraftViewer.RemovedBySource([keys[0], keys[0], keys[2]], [keys[0], keys[0]], keys[2]) &&
              !DraftViewer.RemovedBySource(["", keys[1]], [""], keys[1]),
              "confirm rebuilt controls only from a unique complete ordered source list");
        Check(abc.All(i => Id(i).Length == 64 && i.Str("contentSha256") == digest) &&
            abc.Select(Id).Distinct().Count() == 3 && abc.Select(i => i.Str("transfer")).Distinct().Count() == 3,
            "same original added three times");
        var unknown = Frame([a, Row("b", null)], true);
        Check(!unknown[1].Flag("canRemove") && !unknown[1].Flag("canPreview") &&
            Id(unknown[1]) == "" && unknown[1].Str("transfer") == "", "no guessing when unavailable");
        var ac = Frame([Row("new", a.Source, 75), Row("b", c.Source, 99)]);
        Check(Id(ac[1]) == Id(abc[2]) && Id(ac[0]) == Id(abc[0]) &&
            ac[1].Str("transfer") == abc[2].Str("transfer") && ac[1].Str("imageId") != abc[1].Str("imageId"),
            "deleting middle, full repaint and recycled button");
        Check(Id(Frame([a,c,Row("d",c.Source)])[2]) == Id(abc[2]) &&
              Frame([a,c])[1].Str("transfer") == abc[2].Str("transfer"), "one duplicate removed");
        Check(cache.Resolve("another", [a], false, () => true)["a"].Proof == null &&
              Cache().Resolve(composer, [a], false, () => true)["a"].Proof == null, "composer and session boundaries");
        var changed = PngMarker.Add(Picture(18), c.Source!.Marker!);
        Check(Frame([a,Row("c",Expose(changed))])[1].Str("transfer") == "", "copied marker, different data");

        var x = Row("x", Expose(png)); // Desktop clipboard.
        var y = Row("y", Expose(original,"jpeg")); // Desktop file.
        var xy = Frame([x,y]);
        Check(PinnedSource.KeyForFile(original) == y.Source!.Key &&
            PinnedSource.KeyForFile(png) == x.Source!.Key, "byte-preserving file sources");
        var moved = Frame([Row("new", y.Source, 49), Row("y", x.Source, 92)]);
        Check(Id(xy[0]) != Id(xy[1]) && Id(moved[0]) == Id(xy[1]) && Id(moved[1]) == Id(xy[0]) &&
            moved.All(i => i.Str("transfer") == ""), "desktop JPEG and PNG reordered and rebuilt");
        Check(x.Id("ticket") == Row("x",x.Source,44).Id("ticket") &&
              x.Id("ticket") != Row("x",y.Source).Id("ticket"), "repaint vs replacement");
        var collision = Frame([x,Row("other",x.Source),y]);
        var steady = Frame([x,Row("other",x.Source),y]);
        var contracted = Frame([x,y]);
        Check(Id(collision[0]) != Id(collision[1]) && Id(collision[0]) != Id(xy[0]) &&
              collision.Select(Id).SequenceEqual(steady.Select(Id)) &&
              !collision.Select(Id).Contains(Id(contracted[0])) && Id(contracted[1]) == Id(xy[1]),
              "same truncated prefix with recycled control does not poison unrelated detail");
        Frame([]);
        var uploadFile = new ImageSourceProof(Guid.NewGuid().ToString(), digest);
        cache.ExpectFile(composer, [new("x", "x-image")], y.Source!.Key, uploadFile);
        Check(Frame([x], true)[0].Str("transfer") == "" &&
              Frame([x,y], true)[1].Str("transfer") == "" &&
              Frame([x,y])[1].Str("transfer") == uploadFile.Transfer &&
              Frame([Row("r",y.Source)])[0].Str("transfer") == uploadFile.Transfer,
            "unmodified JPEG offered by file picker");
        Frame([]);
        cache.ExpectFile(composer, [], y.Source.Key, uploadFile);
        Check(Frame([x])[0].Str("transfer") == "" && Frame([y])[0].Str("transfer") == "",
            "a conflicting insertion consumes the offer");
        var fresh = Upload("fresh");
        cache.ClearRenders();
        Check(Frame([fresh])[0].Str("transfer") == "", "pause revokes receipts");
    }
}
