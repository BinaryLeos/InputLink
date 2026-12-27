using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using InputLink;
using static AttachmentSourceChecks;
using Cache = InputLink.DraftImages.PinnedCache;
using Pin = InputLink.PastedImage.Pin;
using Tile = InputLink.DraftImages.Tile;

internal static class DiskIdentityChecks
{
    private static void Check(bool ok, string reason)
    {
        if (!ok) throw new InvalidOperationException("Disk identity: " + reason);
    }

    private static Cache Ready(DraftImages.DiskConflicts? history = null, bool identity = true, object? disk = null) =>
        Cache.Negotiate(JsonSerializer.SerializeToElement(new {
            type = "ready", lease = Fields.Token(), pinnedCache = true, sourceIdentity = identity,
            sourceCache = true, diskCache = disk ?? true }), true, true, history)!;

    private static Tile Row(string key, PinnedSource? source, byte jpeg = 8) =>
        new(-1, [jpeg], key, true, true) { BySource = true, Source = source, ChildKey = key + "-image" };
    private static Pin Control(Tile tile) => new(tile.Key, tile.ChildKey);
    private static string Disk(JsonElement item) => item.Str("diskId");
    private static bool Conflict(JsonElement item) => item.Flag("diskConflict");
    private static string Digest(byte[] b) => Convert.ToHexStringLower(SHA256.HashData(b));

    internal static void Run()
    {
        var target = new TargetInfo("41/500/501/view/42.7/chat", "text", true, new("", 0, 0), true);
        var stamp = new DraftImages.Stamp(Fields.Token(), Fields.Token(), Fields.Token(), 0, Fields.Token());
        string hash = "";
        JsonElement Frame(Cache cache, Tile[] rows, bool partial = false, Pin[]? strip = null, bool live = true,
            TargetInfo? editor = null, bool actions = true, bool pinned = true) =>
            JsonSerializer.SerializeToElement(DraftImages.Frame(pinned ? stamp : stamp with { PinnedScope = "" },
                editor ?? target, rows, actions, cache, _ => "", out hash, partial, () => live, strip: strip));
        JsonElement[] Items(Cache cache, Tile[] rows, bool partial = false, Pin[]? strip = null)
        {
            var frame = Frame(cache, rows, partial, strip);
            Check(frame.Flag("diskCache") && frame.Flag("sourceIdentity"), "negotiated frame");
            return frame.GetProperty("images").EnumerateArray().ToArray();
        }
        static bool Omitted(JsonElement frame) => !frame.TryGetProperty("diskCache", out _) &&
            frame.GetProperty("images").EnumerateArray().All(i =>
                !i.TryGetProperty("diskId", out _) && !i.TryGetProperty("diskConflict", out _));

        var file = Picture(62, jpeg: true);
        var png = ClipboardImage.Encode(file)!;
        string marker = Fields.Token();
        var phone = Row("a", Expose(PngMarker.Add(png, marker)));
        var data = Row("b", Expose(png));
        var path = Row("c", Expose(file, "jpeg"));
        Tile[] all = [phone, data, path];
        var old = Cache.Negotiate(JsonSerializer.SerializeToElement(new {
            type = "ready", lease = Fields.Token(), sourceIdentity = true, pinnedCache = true }), true, true)!;
        var first = Ready();
        Check(Omitted(Frame(old, all)) && Omitted(Frame(Ready(disk: false), all)) &&
            Omitted(Frame(Ready(disk: "true"), all)) && Omitted(Frame(Ready(identity: false), all)) &&
            Omitted(Frame(first, all, pinned: false)) && Omitted(Frame(first, all, actions: false)) &&
            Omitted(Frame(first, all, editor: target with { Mixed = true })) &&
            Omitted(Frame(first, all, editor: target with { Kind = "password" })),
            "not offered to legacy, malformed, mixed, disabled or sensitive targets");
        var proof = new ImageSourceProof(Guid.NewGuid().ToString(), Digest(file));
        first.Register(first.Composer(target.Key), marker, phone.Source!.Key, proof);
        var original = Items(first, all);
        Check(original[0].Str("transfer") == proof.Transfer && original.Select(Disk).Distinct().Count() == 3 &&
            original.Zip(all).All(t => Disk(t.First) == Digest(Encoding.UTF8.GetBytes(
                "InputLink/disk-cache/v1/" + t.Second.Source!.Key)) &&
                !t.First.TryGetProperty("diskConflict", out _) && !t.First.GetRawText().Contains(marker) &&
                !t.First.GetRawText().Contains(t.Second.Source.Key)), "domain and metadata boundaries");

        var fresh = Ready();
        stamp = new(Fields.Token(), Fields.Token(), Fields.Token(), 19, Fields.Token());
        target = target with { Key = "29/130/131/view/1.2/chat" };
        var rebuilt = Items(fresh, [Row("r", path.Source, 51), Row("s", phone.Source, 52), Row("t", data.Source, 53)]);
        Check(rebuilt.Select(Disk).SequenceEqual(new[] { Disk(original[2]), Disk(original[0]), Disk(original[1]) }) &&
            rebuilt.All(row => row.Str("transfer") == "" && row.Str("contentSha256") == "" &&
                original.All(before => before.Str("sourceId") != row.Str("sourceId") &&
                    before.Str("imageId") != row.Str("imageId"))), "three sources survive restart without action grants");
        var second = Row("2", Expose(PngMarker.Add(png, Fields.Token())));
        var uploads = Items(fresh, [phone, second, path]);
        var removed = Items(fresh, [phone, Row("2", path.Source)]);
        Check(Disk(uploads[0]) != Disk(uploads[1]) && Disk(uploads[0]) == Disk(removed[0]) &&
            Disk(uploads[2]) == Disk(removed[1]) && !removed.Any(Conflict),
            "different markers and recycled slot after middle removal");
        var partial = Items(fresh, [phone, Row("x", null), data], true);
        Check(!partial[1].TryGetProperty("diskId", out _) && !partial[1].TryGetProperty("diskConflict", out _) &&
            Disk(partial[0]) == Disk(original[0]) && Disk(partial[2]) == Disk(original[1]) &&
            Items(fresh, [phone, Row("a", null)], true).All(r => Disk(r) == "") &&
            Items(fresh, [phone, data with { ChildKey = phone.ChildKey }], true).All(r => Disk(r) == "") &&
            Frame(fresh, all, live: false).GetProperty("images").EnumerateArray().All(r => Disk(r) == ""),
            "obscured, duplicate control and stale reads never grant a key");

        var complete = Expose(Convert.FromBase64String(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+yRZkAAAAASUVORK5CYII="));
        var twins = Items(fresh, [Row("1", complete), Row("2", complete)]);
        Check(complete.Complete != null && Disk(twins[0]).Length == 64 && Disk(twins[0]) == Disk(twins[1]) &&
            !twins.Any(Conflict), "matching complete data can be shared");

        var other = file.ToArray();
        other[^20] ^= 1;
        var collision = Row("d", Expose(other, "jpeg"));
        Check(path.Source!.Complete == null && path.Source.Key == collision.Source!.Key && Digest(file) != Digest(other),
            "two distinct files, same exposed prefix");
        var history = new DraftImages.DiskConflicts();
        var linked = Ready(history);
        var beforeCollision = Items(linked, [path])[0];
        string beforeHash = hash;
        var ambiguous = Items(Ready(history), [path, collision, phone], true);
        var afterCollision = Items(linked, [path])[0];
        Check(!Conflict(beforeCollision) && Conflict(ambiguous[0]) && Conflict(ambiguous[1]) && !Conflict(ambiguous[2]) &&
            Disk(ambiguous[0]) == Disk(ambiguous[1]) && Disk(afterCollision) == Disk(beforeCollision) &&
            Conflict(afterCollision) && beforeCollision.Str("sourceId") != afterCollision.Str("sourceId") &&
            hash != beforeHash, "revoke a single-source memory ID on a newly discovered conflict");
        Items(linked, []);
        linked.ClearRenders();
        Check(Conflict(Items(Ready(history), [path], true)[0]) && !Conflict(Items(Ready(), [path])[0]),
            "conflict survives lease and focus, not shared across connections");
        var markedTwice = Items(first, [phone, Row("copy", phone.Source)]);
        Check(markedTwice.All(Conflict) && markedTwice.All(t => t.Str("transfer") == "" &&
            t.Str("contentSha256") == "") && markedTwice[0].Str("sourceId") != markedTwice[1].Str("sourceId"),
            "a repeated truncated marker cannot prove the unseen tail");

        var split = Ready();
        Pin[] strip = [Control(path), Control(data), Control(collision)];
        var left = Items(split, [path], true, strip)[0];
        Items(split, [], true);
        var middle = Items(split, [data], true, strip)[0];
        var right = Items(split, [collision], true, strip)[0];
        var repeated = Items(split, [collision], true, strip)[0];
        var back = Items(split, [path], true, strip)[0];
        var recycled = Items(split, [path], false, [Control(path)])[0];
        Check(!Conflict(left) && !Conflict(middle) && Conflict(right) && Conflict(back) && Conflict(recycled) &&
            Disk(left) == Disk(right) && Disk(right) == Disk(recycled) &&
            right.Str("sourceId") == repeated.Str("sourceId") &&
            new[] { left, right, back, recycled }.Select(i => i.Str("sourceId")).Distinct().Count() == 4,
            "disjoint clipped views cannot share a memory ID, even if the remaining control is recycled");
        Items(split, [], true);
        var afterGap = Items(split, [path], false, [Control(path)])[0];
        Check(Conflict(afterGap) && afterGap.Str("sourceId") != recycled.Str("sourceId"),
            "obscured conflicted occurrence must revalidate after a gap");
        var changed = Ready();
        Items(changed, [path], true, strip);
        Check(!Conflict(Items(changed, [collision], true, [Control(collision)])[0]),
            "a rebuilt strip alone is not a collision");
        Check(Disk(Items(changed, [path], true, [Control(data)])[0]) == "",
            "a control outside a verified strip receives no lookup key");
        var receipts = Ready();
        receipts.ExpectFile(receipts.Composer(target.Key), [], path.Source.Key, proof);
        var fileFirst = Items(receipts, [path])[0];
        Items(receipts, []);
        receipts.ExpectFile(receipts.Composer(target.Key), [], collision.Source!.Key,
            new(Guid.NewGuid().ToString(), Digest(other)));
        Check(!Conflict(fileFirst) && Conflict(Items(receipts, [collision])[0]),
            "successive file receipts with contradictory full digests");
        var bounded = new DraftImages.DiskConflicts();
        for (int i = 0; i < 512; i++) bounded.Observe(i.ToString("x64"), true, null);
        Check(Conflict(Items(Ready(bounded), [data])[0]) &&
            !Conflict(Items(Ready(bounded), [Row("full", complete)])[0]),
            "capacity pressure cannot rehabilitate a truncated prefix or block full data");

        var picker = new ReceiverSession.PickerHandoff();
        var pickerMarker = Guid.NewGuid().ToString();
        var fileKey = Fields.Token();
        picker.Pause(JsonSerializer.SerializeToElement(new { type = "idle", picker = pickerMarker,
            lease = stamp.Lease, fileKey }), stamp.Lease, fileKey, target, first, 0);
        Cache? downgraded = Ready(disk: false);
        Check(picker.Resume(pickerMarker, Fields.Token(), fileKey, target, ref downgraded, 1) == null &&
            downgraded?.DiskCache == false, "picker cannot revive a capability the peer removed");
        ConcurrentRebuilds(png, marker, file, other, original);
    }

    private static void ConcurrentRebuilds(byte[] png, string marker, byte[] file, byte[] other, JsonElement[] original)
    {
        // Reparse the source bytes rather than reusing any object from the
        // original connection. Rotate the row order and regenerate every UI
        // identity, lease, ticket and thumbnail without registering receipts.
        var options = new ParallelOptions { MaxDegreeOfParallelism = 4 };
        Parallel.For(0, 24, options, i =>
        {
            var stamp = new DraftImages.Stamp(Fields.Token(), Fields.Token(), Fields.Token(), i, Fields.Token());
            var editor = new TargetInfo($"{100+i}/{200+i}/{300+i}/view/4.{i}/chat", "text", true, new("", 0, 0), true);
            PinnedSource[] sources = [Expose(PngMarker.Add(png, marker)), Expose(png), Expose(file, "jpeg")];
            var tiles = Enumerable.Range(0, sources.Length).Select(j =>
                Row(Fields.Token(), sources[(i + j) % sources.Length], (byte)(i + j))).ToArray();
            var frame = JsonSerializer.SerializeToElement(DraftImages.Frame(stamp, editor, tiles, true, Ready(),
                _ => throw new InvalidOperationException("legacy lookup"), out _));
            var rows = frame.GetProperty("images");
            for (int j = 0; j < tiles.Length; j++)
            {
                var prior = original[(i + j) % sources.Length];
                Check(Disk(rows[j]) == Disk(prior) && !Conflict(rows[j]) && rows[j].Str("transfer") == "" &&
                    rows[j].Str("contentSha256") == "" && rows[j].Str("sourceId") != prior.Str("sourceId") &&
                    rows[j].Str("imageId") != prior.Str("imageId"), "fresh connections and controls");
            }
        });

        // Two accepted file uploads prove incompatible full digests for one
        // prefix. Exactly one can be the first observation, regardless of
        // which subscription wins. The conflict must stay visible thereafter.
        var history = new DraftImages.DiskConflicts();
        var caches = new[] { Ready(history), Ready(history) };
        var observed = new bool[2];
        Parallel.For(0, 2, options, i =>
        {
            var bytes = i == 0 ? file : other;
            var source = Expose(bytes, "jpeg");
            var cache = caches[i];
            cache.ExpectFile("editor", [], source.Key, new(Guid.NewGuid().ToString(), Digest(bytes)));
            observed[i] = cache.Resolve("editor", [Row("file", source)], false, () => true)["file"].DiskConflict;
        });
        Check(observed[0] != observed[1], "conflicting file receipts serialize across subscriptions");
        var path = Row("file", Expose(file, "jpeg"));
        var neighbour = Row("data", Expose(png));
        Parallel.For(0, 64, options, i =>
        {
            var cache = i % 3 == 2 ? Ready(history) : caches[i % 3];
            if (i % 5 == 0) cache.ClearRenders();
            var entries = cache.Resolve("editor", [path, neighbour], i % 2 == 0, () => true);
            Check(entries["file"].DiskConflict && entries["file"].DiskId == Disk(original[2]) &&
                !entries["data"].DiskConflict && entries["data"].DiskId == Disk(original[1]),
                "concurrent clears, partial reads and fresh subscriptions retain just the conflict");
        });
    }
}
