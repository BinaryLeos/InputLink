using System.IO;
using System.Security.Cryptography;
using System.Text.Json;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using InputLink;
using Pin = InputLink.PastedImage.Pin;

internal static class PastedImageChecks
{
    private static void Check(bool ok, string message)
    {
        if (!ok) throw new InvalidOperationException("Image transfer: " + message);
    }

    internal static void Run()
    {
        var pixels = new byte[120 * 240 * 3];
        for (int i = 0; i < pixels.Length; i += 3)
        {
            pixels[i] = (byte)(i / 360);
            pixels[i + 1] = (byte)(i / 3 % 120 * 2);
            pixels[i + 2] = 222;
        }
        var photo = BitmapSource.Create(120, 240, 96, 96, PixelFormats.Bgr24, null, pixels, 360);
        using var png = new MemoryStream();
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(photo));
        encoder.Save(png);
        var file = new ReceivedFile("one.png", png.ToArray());
        string transfer = Guid.NewGuid().ToString("D");
        string digest = Convert.ToHexStringLower(SHA256.HashData(file.Data));
        JsonElement Offer(bool sourceImage = true, string mime = "image/png", string? id = null) =>
            JsonSerializer.SerializeToElement(new { type = "fileOffer", name = file.Name, transfer = id ?? transfer,
                size = -1, draft = true, sourceImage, mime });
        var proof = ImageSourceProof.From(Offer(), file)!;
        var sample = new PastedImage.Sample(photo);
        Check(proof == new ImageSourceProof(transfer, digest) && ImageSourceProof.From(Offer(false), file) == proof &&
            ImageSourceProof.From(Offer(id: "invalid"), file) == null &&
            ImageSourceProof.From(Offer(mime: "image/jpeg"), file) == null &&
            ImageSourceProof.From(Offer(), file with { Name = "other.zip" }) == null,
            "Require canonical transfer, matching name, MIME and header");
        foreach (var result in new[] { "draft", "stored", "failed" })
        foreach (bool gallery in new[] { true, false })
        foreach (bool fallback in new[] { true, false })
        foreach (bool negotiated in new[] { true, false })
        {
            JsonElement last = default;
            using var incoming = new IncomingFile("ticket", Offer(gallery),
                frame => { last = JsonSerializer.SerializeToElement(frame); return true; }, negotiated);
            JsonElement Block(int offset, byte[] data) => JsonSerializer.SerializeToElement(
                new { type = "fileBlock", transfer, offset, data = Convert.ToBase64String(data) });
            string Delivered(ReceivedFile data, bool requested)
            {
                Check(incoming.PastePixels == (gallery && negotiated), "Only gallery selection pastes pixels");
                if (!fallback && incoming.Source is { } source)
                    incoming.Track(PastedImage.Start("ticket", "scope", [], null, source, sample, 100)!);
                return requested && data.Data.SequenceEqual(file.Data) ? result : "bad";
            }
            Check(!incoming.Handle(Offer(gallery), Delivered) &&
                !incoming.Handle(Block(0, file.Data[..17]), Delivered) &&
                !incoming.Handle(Block(17, file.Data[17..]), Delivered) &&
                incoming.Handle(Block(file.Data.Length, []), Delivered) && last.Str("result") == result &&
                last.Str("contentSha256") == (negotiated && !fallback && result == "draft" ? digest : ""),
                "Hash exactly the received chunks, no unsolicited receipt");
        }
        var jpeg = VisibleTile.Encode(new CroppedBitmap(photo, new Int32Rect(2, 62, 116, 116)), pinned: true)!;
        var other = VisibleTile.Encode(BitmapSource.Create(116, 116, 96, 96, PixelFormats.Bgr24, null,
            new byte[116 * 116 * 3], 348), pinned: true)!;
        Check(sample.Consistent(jpeg) && !sample.Consistent(other) && !sample.Consistent([1, 2, 3]),
            "Only a veto for a conflicting manual insert or undecodable thumbnail");
        var a = new Pin("button1", "child1");
        var b = new Pin("button2", "child2");
        var c = new Pin("button3", "child3");
        DraftImages.Tile Tile(Pin pin) => new(-1, jpeg, pin.Button, true, true, "pixels")
            { ChildKey = pin.Child, RenderId = Fields.Token() };
        var first = Tile(a);
        var second = Tile(b);
        var third = Tile(c);
        PastedImage? Pending(Pin[]? after) => PastedImage.Start("ticket", "scope", [a], after, proof, sample, 100);
        var waiting = Pending([a])!;
        Check(!waiting.Observe("ticket", "scope", [first], true, 2750, out _) &&
            !waiting.Observe("ticket", "scope", [second], false, 3000, out _) &&
            waiting.Observe("ticket", "scope", [second, first], true, 4050, out var added) && added == second,
            "Delayed, interrupted read, reordered strip, unique new button after the old 2s cutoff");
        Check(Pending([a, b, c]) == null && Pending([a, a]) == null &&
            Pending([new Pin(a.Button, c.Child), b]) == null &&
            Pending([a, b])!.Observe("ticket", "scope", [first, third], true, 200, out var wrong) && wrong == null,
            "No guessing on a second insertion, reused slot, child replacement or button change");
        foreach (var (ticket, scope, time) in new[] { ("ticket", "scope", 8100), ("next", "scope", 200),
            ("ticket", "other", 200) })
            Check(Pending(null)!.Observe(ticket, scope, [first, second], true, time, out var invalid) && invalid == null,
                "Reject stale inserts");
        var mismatch = Pending([a, b])!;
        Check(!mismatch.Observe("ticket", "scope", [first, second with { Data = other }], true, 500, out var bad) &&
            bad == null, "A nonmatching image cannot claim the transfer");

        static DraftImages.PinnedCache Cache(bool sourceCache = true) =>
            DraftImages.PinnedCache.Negotiate(JsonSerializer.SerializeToElement(
                new { type = "ready", lease = "L", pinnedCache = true, sourceCache }), true, true)!;
        var editor = new TargetInfo("41/500/501/view/42.91/chat", "text", true, new("", 0, 0), Chat: true);
        var cache = Cache();
        var composer = cache.Composer(editor.Key);
        JsonElement Frame(DraftImages.Tile[] images, bool partial = false, string? field = null) =>
            JsonSerializer.SerializeToElement(DraftImages.Frame(new("lease", Fields.Token(), "epoch", 0, "pin"),
                editor with { Key = field ?? editor.Key }, images, true, cache, _ => "", out _, partial))
                .GetProperty("images");
        cache.Bind(composer, second, proof, () => true);
        var original = Frame([first, second])[1];
        var duplicate = proof with { Transfer = Guid.NewGuid().ToString("D") };
        cache.Bind(composer, third, duplicate, () => true);
        var ordered = Frame([third, second, first]);
        Check(original.Str("transfer") == transfer && original.Str("contentSha256") == digest &&
            ordered[0].Str("contentSha256") == digest && ordered[0].Str("transfer") == duplicate.Transfer &&
            ordered[1].Str("transfer") == transfer && ordered[1].Str("imageId") != original.Str("imageId") &&
            !ordered[2].TryGetProperty("contentSha256", out _), "Repeated identical photos retain different receipts");
        Frame([], partial: true);
        cache.KeepOnly(composer);
        var changed = new DraftImages.Tile(-1, other, b.Button, true, true, "changed")
            { ChildKey = b.Child, RenderId = Fields.Token() };
        Check(Frame([second], field: "other")[0].Str("transfer") == "" &&
            Frame([changed], partial: true)[0].Str("transfer") == "" &&
            Frame([second with { ChildKey = "other" }], partial: true)[0].Str("transfer") == "" &&
            Frame([second with { RenderId = Fields.Token() }])[0].Str("transfer") == transfer &&
            Frame([second], field: "41/500/502/new/42.91/chat")[0].Str("transfer") == transfer,
            "Restore same composer across HWND changes, never a different rendering, child or editor");
        Frame([]);
        Check(Frame([second])[0].Str("transfer") == "", "Confirmed removal revokes the binding");
        cache.Bind(composer, second, proof, () => false);
        Check(Frame([second])[0].Str("transfer") == "", "Late captures cannot restore cleared data");
        cache.Bind(composer, second, proof, () => true);
        cache.ClearRenders();
        Check(Frame([second])[0].Str("transfer") == "", "Ordinary backgrounding clears image sources");
        cache = Cache(false);
        cache.Bind(cache.Composer(editor.Key), second, proof, () => true);
        Check(!Frame([second])[0].TryGetProperty("contentSha256", out _), "Legacy peer omits proofs");
        Console.WriteLine("Source image receipts, delayed paste, changes, duplicates and isolation OK");
    }
}
