using System.Security.Cryptography;
using System.Text.Json;
using System.Windows;
using InputLink;
using static AttachmentSourceChecks;
using Cache = InputLink.DraftImages.PinnedCache;
using Pin = InputLink.PastedImage.Pin;
using Tile = InputLink.DraftImages.Tile;

// The only inputs here are generated image bytes and a synthetic UIA
// layout. In particular no real scroll, clipboard, screen or app is used.
internal static class PinnedPageChecks
{
    private static void Check(bool ok, string why)
    {
        if (!ok) throw new InvalidOperationException("Pinned paging: " + why);
    }

    private static Cache Ready(object? strip = null, bool identity = true, bool disk = true) =>
        Cache.Negotiate(JsonSerializer.SerializeToElement(new {
            type = "ready", lease = Fields.Token(), pinnedCache = true, sourceIdentity = identity,
            sourceCache = true, diskCache = disk, pinnedStrip = strip ?? true }), true, true)!;

    private static Pin Control(Tile tile) => new(tile.Key, tile.ChildKey);
    private static JsonElement[] Rows(JsonElement frame) => frame.GetProperty("images").EnumerateArray().ToArray();

    internal static void Run()
    {
        Layout();
        var cache = Ready();
        var target = new TargetInfo("1/2/3/view/4.5/chat", "text", true, new("", 0, 0), true);
        var stamp = new DraftImages.Stamp(Fields.Token(), Fields.Token(), Fields.Token(), 0, Fields.Token());
        string hash = "";
        DraftImages.Strip? page = null;
        JsonElement Frame(Cache client, Tile[] visible, Pin[]? controls, bool live = true, bool actions = true)
        {
            page = null;
            return JsonSerializer.SerializeToElement(DraftImages.Frame(stamp, target, visible, actions, client,
                _ => "", out hash, partial: visible.Length != controls?.Length, live: () => live,
                strip: controls, describe: p => page = p));
        }
        string composer = cache.Composer(target.Key);
        var jpg = Picture(51, jpeg: true);
        var png = ClipboardImage.Encode(jpg)!;
        var digest = Convert.ToHexStringLower(SHA256.HashData(jpg));
        var cards = new List<Tile>();
        var ids = new List<string>();
        var transfers = new List<string>();
        var empty = Frame(cache, [], []);
        Check(empty.Flag("pinnedStrip") && empty.Num("pinnedTotal") == 0 && Rows(empty).Length == 0,
            "confirmed empty strip");
        for (int i = 0; i < 64; ++i)
        {
            string marker = Fields.Token();
            var encoded = PngMarker.Add(png, marker);
            var proof = new ImageSourceProof(Guid.NewGuid().ToString("D"), digest);
            string key = PinnedSource.KeyForPng(encoded)!;
            var diskId = cache.Register(composer, marker, key, proof);
            Check(diskId?.Length == 64 && !ids.Contains(diskId) &&
                cache.Register(composer, marker, key, proof) == null, "one receipt per marked upload");
            ids.Add(diskId!);
            transfers.Add(proof.Transfer);
            cards.Add(new(-1, [(byte)i], $"button{i}", true, true)
                { BySource = true, ChildKey = $"child{i}", Source = Expose(encoded) });
            string prior = hash;
            var frame = Frame(cache, cards.Take(5).ToArray(), cards.Select(Control).ToArray());
            Check(hash != prior && frame.Flag("pinnedStrip") && frame.Num("pinnedTotal") == i + 1 &&
                frame.Str("stripId").Length == 32 && frame.Str("stripId").All(char.IsAsciiHexDigitLower) &&
                Rows(frame).Length == Math.Min(i + 1, 5) &&
                Rows(frame).Select(r => r.Num("stripIndex")).SequenceEqual(Enumerable.Range(0, Math.Min(i + 1, 5))) &&
                (i < 5 || !frame.GetRawText().Contains(diskId!)), "even a hidden append changes the page digest");
        }
        var all = cards.ToArray();
        var pins = all.Select(Control).ToArray();
        string stripId = page!.Id;
        var last = Frame(cache, all[^5..], pins);
        Check(last.Str("stripId") == stripId && Rows(last).Length == 5 &&
            Rows(last).Select(r => r.Num("stripIndex")).SequenceEqual([59, 60, 61, 62, 63]),
            "same order when scrolled to end");
        for (int i = 63; i >= 0; --i)
        {
            var frame = Frame(cache, [all[i]], pins);
            var row = Rows(frame).Single();
            Check(frame.Str("stripId") == stripId && row.Num("stripIndex") == i &&
                row.Str("diskId") == ids[i] && row.Str("transfer") == transfers[i] &&
                row.Str("contentSha256") == digest, "single visible image, original upload receipt intact");
        }
        var partial = Frame(cache, [all[2], all[4], all[5] with { Source = null }], pins);
        var rows = Rows(partial);
        Check(rows.Select(r => r.Num("stripIndex")).SequenceEqual([2, 4, 5]) &&
            rows[2].Str("diskId") == "" && !rows[2].Flag("canRemove") && !rows[2].Flag("canPreview"),
            "covered gap and display-only row keep their exact positions");
        var rebuilt = Ready();
        var oldTicket = stamp;
        stamp = stamp with { Epoch = Fields.Token(), Revision = 4 };
        Check(Frame(cache, all[..5], pins).Str("stripId") == stripId, "text changes preserve order");
        Request(page!, stamp, oldTicket);
        var rejoined = Frame(rebuilt, [all[35]], pins);
        Check(rejoined.Str("stripId") != stripId && Rows(rejoined)[0].Str("diskId") == ids[35] &&
            Rows(rejoined)[0].Str("transfer") == "", "reconnect without receipt restores only the disk key");
        var changed = all.Where((_, i) => i != 1).ToArray();
        var moved = Frame(cache, changed[..4], changed.Select(Control).ToArray());
        Check(moved.Str("stripId") != stripId && Rows(moved)[1].Str("diskId") == ids[2],
            "remove the middle, the third original follows its own bytes");
        var swapped = pins.ToArray();
        (swapped[30], swapped[31]) = (swapped[31], swapped[30]);
        Check(Frame(cache, all[..5], swapped).Str("stripId") != stripId, "hidden reorder invalidates grants");
        static bool Missing(JsonElement frame) => !frame.TryGetProperty("pinnedStrip", out _) &&
            !frame.TryGetProperty("stripId", out _) && !frame.TryGetProperty("pinnedTotal", out _) &&
            Rows(frame).All(r => !r.TryGetProperty("stripIndex", out _));
        Check(Missing(Frame(cache, all[..2], null)) && Missing(Frame(cache, all[..2], pins, live: false)) &&
            Missing(Frame(cache, all[..2], pins, actions: false)) &&
            Missing(Frame(cache, all[..2], [.. pins, new("extra", "child")])) &&
            Missing(Frame(cache, all[..2], [.. pins[..63], pins[0]])) &&
            Missing(Frame(cache, [all[2], all[0]], pins)) &&
            Missing(Frame(cache, all[..2], [pins[0], new("button1", "changed")])),
            "missing, disabled, malformed, stale and ambiguous controls do not grant paging");
        foreach (var legacy in new[] { Ready(false), Ready("true"), Ready(identity: false), Ready(disk: false) })
        {
            var legacyFrame = Frame(legacy, all[..5], pins);
            Check(Missing(legacyFrame) && Rows(legacyFrame).Length == 5, "no implicit paging for older peers");
        }
        // Before pinnedStrip, the hidden insertion could not trigger an
        // update because all five visible rows and their pixels stayed put.
        var priorClient = Ready(false);
        Frame(priorClient, all[..5], pins[..6]);
        var previous = hash;
        Frame(priorClient, all[..5], pins[..7]);
        Check(previous == hash, "reproduce the old hidden insertion");
        Receipt(jpg, png, digest);

        // Keep all new uploads offscreen until the next page. Include a
        // second insertion of the exact same PNG and a fresh connection.
        var gallery = Ready();
        var input = ClipboardImageChecks.WithMetadata(Picture(62));
        var originalHash = Convert.ToHexStringLower(SHA256.HashData(input));
        var scroll = all.Take(5).ToList();
        var hidden = new List<string>();
        for (int n = 6; n <= 8; ++n)
        {
            var marker = Fields.Token();
            var clipboard = ClipboardImage.Encode(input);
            Check(clipboard != null, "static PNG with text must get an upload marker");
            var tagged = PngMarker.Add(clipboard!, marker);
            var proof = new ImageSourceProof(Guid.NewGuid().ToString("D"), originalHash);
            var disk = gallery.Register(gallery.Composer(target.Key), marker, PinnedSource.KeyForPng(tagged)!, proof);
            Check(disk != null && !hidden.Contains(disk), "independent receipt for repeated gallery PNG");
            hidden.Add(disk!);
            scroll.Add(new(-1, [1], $"extra{n}", true, true)
                { BySource = true, ChildKey = $"extra-child{n}", Source = Expose(tagged) });
            var head = Frame(gallery, scroll.Take(5).ToArray(), scroll.Select(Control).ToArray());
            Check(head.Num("pinnedTotal") == n && Rows(head).Length == 5, "only five visible on append");
        }
        foreach (var client in new[] { gallery, Ready() })
        {
            var tail = Rows(Frame(client, scroll.Skip(3).ToArray(), scroll.Select(Control).ToArray()))[2..];
            Check(tail.Select(r => r.Str("diskId")).SequenceEqual(hidden) &&
                tail.All(r => r.Str("contentSha256") == (client == gallery ? originalHash : "")),
                "marked PNGs at 6, 7 and 8 retain their own disk IDs after scrolling and reconnecting");
        }
    }

    private static void Layout()
    {
        var viewport = new Rect(1237, 796, 667, 130);
        // Captured geometry of a five-wide composer, evaluated at either
        // edge and mid-drag for every possible requested card.
        foreach (int n in Enumerable.Range(6, 59))
        foreach (double percent in new double[] { 0, 31.5, 100 })
        foreach (int requested in Enumerable.Range(0, n))
        {
            int width = n * 130 + 16;
            double extent = width - viewport.Width;
            Rect Card(double offset) => new(1249 + requested * 130 - offset, 800, 122, 122);
            double? next = PinnedBounds.ScrollPercent(viewport, Card(extent * percent / 100), percent,
                100 * viewport.Width / width);
            Check(next is >= 0 and <= 100 && viewport.Contains(Card(Math.Round(next.Value * extent / 100))),
                "position remains inside the horizontal viewport");
        }
        var tile = new Rect(1237, 800, 122, 122);
        Check(PinnedBounds.ScrollPercent(viewport, tile, 0, 100) == null &&
            PinnedBounds.ScrollPercent(viewport, tile, -1, 70) == null &&
            PinnedBounds.ScrollPercent(viewport, tile, 0, double.NaN) == null &&
            PinnedBounds.ScrollPercent(viewport, Rect.Empty, 30, 70) == null, "reject invalid geometry");
        var entries = Enumerable.Range(0, 64).Select(i =>
            new PinnedBounds.Entry($"b{i}", tile, null!, null, $"c{i}")).ToArray();
        for (int count = 1; count <= entries.Length; ++count)
        for (int i = 0; i < count; ++i)
        {
            var visible = PinnedBounds.Page(entries[..count], new($"b{i}", $"c{i}"));
            Check(visible.Length == Math.Min(8, count) && visible.Contains(entries[i]) &&
                (i == 0 || visible.Contains(entries[i - 1])) &&
                (i == count - 1 || visible.Contains(entries[i + 1])), "center the requested card in wide views");
        }
        Check(PinnedBounds.Page(entries, new("b32", "other")).SequenceEqual(entries[..8]),
            "a replaced child does not inherit the requested item");
    }

    private static void Request(DraftImages.Strip page, DraftImages.Stamp stamp, DraftImages.Stamp stale)
    {
        var request = Guid.NewGuid().ToString("D");
        JsonElement Message(int i, string? nonce = null) => JsonSerializer.SerializeToElement(new {
            type = "pinnedPage", id = stamp.Ticket, lease = stamp.Lease, epoch = stamp.Epoch, revision = stamp.Revision,
            pinnedScope = stamp.PinnedScope, stripId = page.Id, index = i, request = nonce ?? request });
        var msg = Message(63);
        Check(page.Accepts(msg, stamp, 63) && page.Accepts(Message(0), stamp, 0) &&
            !page.Accepts(msg, stale, 63) && !page.Accepts(msg, stamp with { Lease = Fields.Token() }, 63) &&
            !page.Accepts(msg, stamp with { Ticket = Fields.Token() }, 63) &&
            !page.Accepts(msg, stamp with { Revision = stamp.Revision + 1 }, 63) &&
            !page.Accepts(msg, stamp with { PinnedScope = Fields.Token() }, 63) &&
            !page.Accepts(Message(-1), stamp, -1) && !page.Accepts(Message(64), stamp, 64) &&
            !page.Accepts(Message(3, Guid.Empty.ToString("D")), stamp, 3) &&
            !(page with { Id = Fields.Token() }).Accepts(msg, stamp, 63), "only exact current requests");
    }

    private static void Receipt(byte[] jpg, byte[] png, string digest)
    {
        foreach (var result in new[] { "draft", "stored", "failed" })
        foreach (bool gallery in new[] { true, false })
        foreach (bool strip in new[] { true, false })
        foreach (bool valid in new[] { true, false })
        {
            var cache = Ready(strip);
            var transfer = Guid.NewGuid().ToString("D");
            var offer = JsonSerializer.SerializeToElement(new { type = "fileOffer", transfer, name = "test.jpg",
                size = jpg.Length, mime = "image/jpeg", draft = true, sourceImage = gallery });
            JsonElement last = default;
            using var receiver = new IncomingFile("editor", offer, m =>
                { last = JsonSerializer.SerializeToElement(m); return true; }, true);
            string? key = null;
            string Deliver(ReceivedFile _, bool requested)
            {
                string marker = Fields.Token();
                var proof = receiver.Source!;
                var disk = cache.Register("composer", marker, PinnedSource.KeyForPng(PngMarker.Add(png, marker))!, proof);
                key = disk;
                receiver.Track(valid ? proof : proof with { }, disk);
                return requested ? result : "failed";
            }
            JsonElement Block(int offset, byte[] data) =>
                JsonSerializer.SerializeToElement(new { type = "fileBlock", transfer, offset, data });
            bool ok = result == "draft" && valid;
            Check(!receiver.Handle(offer, Deliver) && !receiver.Handle(Block(0, jpg), Deliver) &&
                receiver.Handle(Block(jpg.Length, []), Deliver) && last.Str("type") == "fileResult" &&
                last.Str("transfer") == transfer && last.Str("contentSha256") == (ok ? digest : "") &&
                (ok && gallery && strip ? key?.Length == 64 && last.Str("diskId") == key :
                    !last.TryGetProperty("diskId", out _)), "never persist failed, foreign, file or legacy uploads");
        }
    }
}
