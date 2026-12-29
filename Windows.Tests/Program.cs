using System.IO;
using System.Runtime.InteropServices;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using System.Windows.Media.Imaging;
using InputLink;

internal static class Program
{
    // Standalone integration checks. No saved preferences, real input controls or LAN peers.
    [STAThread]
    private static int Main()
    {
        try { RunChecks(); }
        catch (Exception e)
        {
            Console.Error.WriteLine($"InputLink checks failed ({e.GetType().Name}): {e.Message}");
            return 1;
        }
        Console.WriteLine("All InputLink checks passed.");
        return 0;
    }

    private static void RunChecks()
    {
        var temp = Directory.CreateDirectory(Path.Combine(AppContext.BaseDirectory, "test-" + Guid.NewGuid().ToString("N")));
        try
        {
            Patches();
            LiveComposition();
            TextPaste();
            AutomationRanges();
            MixedContent();
            InlinePictureBounds();
            DraftPreviews();
            DraftViewerTiming();
            PinnedCacheFrames();
            PickerHandoff();
            PinnedPixels();
            PinnedRepaints();
            DraftPhotoChecks.Run();
            ClipboardImageChecks.Run();
            PastedImageChecks.Run();
            ScrollChecks.Run();
            PinnedPageChecks.Run();
            DeletionChecks.Run();
            UploadTranslationChecks.Run();
            PinnedSourceChecks.Run();
            AttachmentSourceChecks.Run();
            DiskIdentityChecks.Run();
            Editors();
            ShortcutChecks.Run();
            MouseChecks.Run();
            PointerSessionChecks.Run();
            PointerDisplayChecks.Run();
            DesktopCaptureChecks.Run();
            DesktopEncoderChecks.Run();
            DesktopStreamChecks.Run(temp.FullName);
            FilePicker();
            ChatFiles();
            UpdateChecks.Run().GetAwaiter().GetResult();
            Sender();
            Codes(temp.FullName);
            Transport(temp.FullName).GetAwaiter().GetResult();
        }
        finally { temp.Delete(recursive: true); }
    }

    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern nint CreateWindowEx(int flags, string cls, string text, int style, int x, int y,
        int width, int height, nint parent, nint menu, nint module, nint data);
    [DllImport("user32.dll")] private static extern bool DestroyWindow(nint window);

    private static void DraftPreviews()
    {
        // The active composer contained three images, but only the attachment
        // above the editor was nested in a matching tile and image button.
        var panel = new System.Windows.Rect(0, 0, 727, 228);
        var editor = new System.Windows.Rect(12, 144, 703, 40);
        var img = new System.Windows.Rect(12, 12, 122, 122);
        var tool = new System.Windows.Rect(16, 195, 21, 21);
        Check(PinnedBounds.Readable(panel, editor) && PinnedBounds.Readable(editor, editor) &&
            !PinnedBounds.Readable(System.Windows.Rect.Empty, editor) &&
            !PinnedBounds.Readable(panel, new(20, 30, 0, 0)) &&
            !PinnedBounds.Readable(panel, new(20, 300, 90, 15)) &&
            !PinnedBounds.Readable(new(0, 0, 1200, 1000), editor),
            "A real empty composer can shrink to the editor; missing, clipped or unbounded layouts are unknown");
        Check(PinnedBounds.Fits(panel, editor, img, img, img) &&
            !PinnedBounds.Fits(panel, editor, tool, tool, tool) &&
            !PinnedBounds.Fits(panel, editor, img, panel, img) &&
            !PinnedBounds.Fits(panel, editor, img, img, panel) &&
            !PinnedBounds.Fits(new System.Windows.Rect(0, 0, 900, 1220), editor, img, img, img),
            "Require a scoped image button above the composer");
        var chat = new TargetInfo("t", "text", true, new TextSnapshot("x", 1, 1), Chat: true);
        Check(DraftImages.Eligible(chat, true) && !DraftImages.Eligible(chat, false) &&
            !DraftImages.Eligible(chat with { Kind = "password" }, true) &&
            !DraftImages.Eligible(chat with { Chat = false }, true) &&
            !DraftImages.Eligible(chat with { Snapshot = null }, true) &&
            !DraftImages.Eligible(chat with { Mixed = true }, true) &&
            DraftImages.Eligible(chat with { Mixed = true, Snapshot = new TextSnapshot("\uFFFC", 1, 1) }, true),
            "Only allow negotiated non-secret mirrored chat previews");
        var pixels = new byte[900 * 600 * 3];
        new Random(17).NextBytes(pixels);
        var bitmap = BitmapSource.Create(900, 600, 96, 96, System.Windows.Media.PixelFormats.Bgr24,
            null, pixels, 900 * 3);
        var data = VisibleTile.Encode(bitmap);
        var pinBytes = VisibleTile.Encode(new CroppedBitmap(bitmap, new System.Windows.Int32Rect(0, 0, 384, 384)), pinned: true);
        Check(pinBytes != null && pinBytes.Length * 8 <= DraftImages.ByteLimit, "Eight high DPI attachments fit a frame");
        Check(data is { Length: > 0 and <= 131072 }, "Bounded preview");
        using var stream = new MemoryStream(data!);
        var decoded = new JpegBitmapDecoder(stream, BitmapCreateOptions.None, BitmapCacheOption.OnLoad);
        Check(decoded.Frames[0].PixelWidth == 512 && decoded.Frames[0].PixelHeight <= 342, "Preview scaling");
        Check(VisibleTile.Read(0, img) == null, "No window means no pixels");
        Check(PinnedBounds.RemoveButton(img, new(122, 8, 16, 16), "移除图片") &&
              !PinnedBounds.RemoveButton(img, new(122, 8, 16, 16), "发送") &&
              !PinnedBounds.RemoveButton(img, new(24, 45, 16, 16), "删除图片") &&
              !PinnedBounds.RemoveButton(img, img, "移除附件"), "Only the exact remove control");
        Check(DraftViewer.CloseLabel("关闭查看器") && !DraftViewer.CloseLabel("关闭") &&
            DraftViewer.Removed(["a", "b"], ["a"], "b") && !DraftViewer.Removed(["a", "b"], ["b"], "b") &&
            !DraftViewer.Removed(["a", "b"], [], "b"), "Verify modal scope and exact removal");
        var first = new DraftImages.Tile(0, [1,2], "", false, true);
        var next = new DraftImages.Tile(1, [2,3], "", false, true);
        var stamp = new DraftImages.Stamp("lease", "field", "epoch", 4, "scope");
        var legacy = stamp with { PinnedScope = "" };
        Check(stamp.Matches(stamp with { Revision = 6 }) && stamp.Matches(stamp with { Epoch = "editor" }) &&
            !stamp.Matches(stamp with { Lease = "new" }) && !stamp.Matches(stamp with { Ticket = "other" }) &&
            !stamp.Matches(stamp with { PinnedScope = "reset" }) && !stamp.Matches(legacy) &&
            !legacy.Matches(legacy with { Revision = 5 }), "Only the same negotiated strip ignores typing");
        var a = new DraftImages.Tile(-1, [1], "a", true, true);
        var b = new DraftImages.Tile(-1, [2], "b", true, true);
        DraftImages.PendingChange? pending = null;
        Check(!DraftImages.ConfirmLoss([a, b], [], ref pending) &&
            DraftImages.ConfirmLoss([a, b], [a, b], ref pending) &&
            !DraftImages.ConfirmLoss([a, b], [a], ref pending) &&
            !DraftImages.ConfirmLoss([a, b], [b], ref pending) &&
            DraftImages.ConfirmLoss([a, b], [b], ref pending) &&
            DraftImages.ConfirmLoss([a], [b], ref pending) &&
            !DraftImages.ConfirmLoss([b], [], ref pending) &&
            DraftImages.ConfirmLoss([b], [], ref pending), "Confirm a missing tile independently of single-frame loss");
        Check(VisibleTile.ReadBatch(0, [img, img], () => false) is [null, null] &&
            VisibleTile.ReadBatch(0, [img, img], () => true) is [null, null], "Require a live and visible batch");
        Check(DraftImages.Merge([first, next], [first]).SequenceEqual([first, next]) &&
            DraftImages.Merge([first], []).Length == 0 && first.Id("same").Length == 32 &&
            first.Id("same") != first.Id("another") && first.Id("same") != next.Id("same"), "Stable scoped previews");
        var session = new FileTarget();
        string scope = session.Offer("phone", "chat"), transfer = Guid.NewGuid().ToString();
        session.Remember(scope, first.Fingerprint, transfer);
        session.Suspend("phone");
        Check(session.Recall(scope, first.Fingerprint) == "" && session.Offer("phone", "chat") == scope &&
            session.Recall(scope, first.Fingerprint) == transfer &&
            session.Recall(session.Offer("phone","new"), first.Fingerprint) == "", "Picker scope expires on target change");
        Check(SelectedPicture.LocalImage(@"C:\Temp\sample.png") &&
            !SelectedPicture.LocalImage(@"\\server\share\img.jpg") &&
            !SelectedPicture.LocalImage(@"C:\img.txt:foo.bmp") &&
            !SelectedPicture.LocalImage(@"C:\src\..\secret.png") &&
            !SelectedPicture.LocalImage(@"C:\img.html"), "Reject URL, remote, ADS, traversal and non-image sources");
        using var detail = new MemoryStream(VisibleTile.Encode(bitmap, true)!);
        Check(BitmapFrame.Create(detail).PixelWidth == 900, "Preserve detail above thumbnail size");
        Console.WriteLine("Composer scope, visibility, attachment geometry and bounded JPEG OK");
    }

    private static void DraftViewerTiming()
    {
        // Viewer opens before Chromium finishes replacing the image node.
        // First crop is obscured, then the layout moves during a successful
        // crop. Only the final stable capture may escape the open dialog.
        var small = new System.Windows.Rect(2, 4, 320, 240);
        var large = new System.Windows.Rect(2, 4, 960, 720);
        int scans = 0, captures = 0;
        System.Windows.Rect Bounds() => ++scans switch
        {
            1 => System.Windows.Rect.Empty,
            2 => throw new System.Windows.Automation.ElementNotAvailableException(),
            3 or 4 or 5 => small,
            _ => large
        };
        byte[]? Capture(System.Windows.Rect area)
        {
            if (++captures == 1) return null;
            return area == large ? [2] : [1];
        }
        Check(DraftViewer.ReadStable(() => true, Bounds, Capture) is [2] && captures == 3,
            "Wait for a stable modal and ignore unavailable, obscured and changing crops");
        bool active = true;
        Check(DraftViewer.ReadStable(() => active, () => large, _ => { active = false; return [3]; }) == null &&
            DraftViewer.ReadStable(() => false, () => throw new Exception(), _ => throw new Exception()) == null,
            "Discard a detail on focus or lease loss and never reopen its viewer");
        var focus = new DraftViewer.FocusTiming();
        Check(!focus.Settled(true, 0) && !focus.Settled(true, 100) && !focus.Settled(false, 130) &&
            !focus.Settled(false, 190) && focus.Settled(false, 215) && !focus.Settled(true, 260),
            "Wait out a fleeting return to the editor before the viewer restores the trigger");
        focus.Reset();
        Check(!focus.Settled(true, 420) && focus.Settled(true, 575),
            "Require a fresh interval of stable editor focus after a missing UIA element");
        string[] keys = ["a", "b"];
        Check(FocusEditor.SameStrip(keys, keys) &&
            !FocusEditor.SameStrip(keys, ["b", "a"]) && !FocusEditor.SameStrip(keys, ["other", "b"]) &&
            !FocusEditor.SameStrip(keys, ["a"]) && !FocusEditor.SameStrip(["a", "a"], ["a", "a"]) &&
            !FocusEditor.SameStrip([], []), "A changed child HWND requires all unique button IDs in order");
        var requested = new DraftImages.Tile(-1, [2, 3], "b", true, true, "raw");
        var exact = new DraftImages.Alignment("raw") { Found = "raw" };
        Check(FocusEditor.SamePhoto(requested, "b", [2, 3], exact) &&
            !FocusEditor.SamePhoto(requested, "a", [2, 3], exact) &&
            !FocusEditor.SamePhoto(requested, "b", [2, 4], exact) &&
            !FocusEditor.SamePhoto(requested, "b", null, exact) &&
            !FocusEditor.SamePhoto(requested, "b", [2, 3], null) &&
            !FocusEditor.SamePhoto(requested, "b", [2, 3], new("raw") { Found = "other" }) &&
            !FocusEditor.SamePhoto(requested, "b", [2, 3], new("other") { Found = "other" }),
            "Verify only the requested button's full raw pixels and JPEG even if a sibling is hovered");

        var a = new DraftImages.Tile(-1, [1], "a", true, true);
        var b = new DraftImages.Tile(-1, [2], "b", true, true);
        var fade = new DraftImages.Tile(-1, [3], "a", true, true);
        var unavailable = a with { Preview = false };
        DraftImages.PendingChange? pending = null;
        Check(!DraftImages.ConfirmLoss([a, b], [fade, b], ref pending) &&
            DraftImages.ConfirmLoss([a, b], [a, b], ref pending) &&
            !DraftImages.ConfirmLoss([a, b], [unavailable, b], ref pending) &&
            DraftImages.ConfirmLoss([a, b], [unavailable, b], ref pending) &&
            !DraftImages.ConfirmLoss([a, b], [fade, b], ref pending) &&
            DraftImages.ConfirmLoss([a, b], [fade, b], ref pending) &&
            DraftImages.ConfirmLoss([a], [a, b], ref pending) &&
            DraftImages.ConfirmLoss([a], [b], ref pending) && fade.Id("chat") != a.Id("chat"),
            "Reject a transitional viewer frame, confirm sustained changes, preserve distinct identities");
        Check(!DraftImages.ConfirmLoss([a], [fade], ref pending) &&
            !DraftImages.ConfirmLoss([a], [unavailable], ref pending) &&
            !DraftImages.ConfirmLoss([a], [fade], ref pending) &&
            DraftImages.ConfirmLoss([a], [a], ref pending),
            "Changing pixel and capability samples do not corroborate each other");
        for (byte i = 1; i <= 4; i++)
            Check(DraftImages.ConfirmLoss([a], [new DraftImages.Tile(-1, [(byte)(i + 10)], "a", true, true)],
                ref pending) == (i == 4), "Do not leave a replaced or animated image stale indefinitely");
        Console.WriteLine("Viewer loading, focus loss and transient thumbnail frames OK");
    }

    private static void PinnedCacheFrames()
    {
        static DraftImages.PinnedCache? Negotiate(object ready, bool pinned = true, bool actions = true) =>
            DraftImages.PinnedCache.Negotiate(JsonSerializer.SerializeToElement(ready), pinned, actions);
        var ready = new { type = "ready", lease = "L", pinnedCache = true };
        var cache = Negotiate(ready);
        Check(cache != null && Negotiate(ready, false) == null && Negotiate(ready, true, false) == null &&
              Negotiate(new { type = "idle", lease = "L", pinnedCache = true }) == null &&
              Negotiate(new { type = "ready", lease = "L" }) == null &&
              Negotiate(new { type = "ready", lease = "L", pinnedCache = "true" }) == null &&
              Negotiate(new { type = "ready", pinnedCache = true }) == null,
            "Only a valid foreground ready with pinned images, image actions and explicit opt-in enables cache IDs");

        var editor = new TargetInfo("41/500/501/local-view/42.910.2/chat", "text", true, new("local draft", 0, 0), Chat: true);
        var tile = new DraftImages.Tile(-1, [1, 2, 3], "local-button-1", true, true);
        var sibling = new DraftImages.Tile(-1, [1, 2, 3], "local-button-2", true, true);
        var changed = new DraftImages.Tile(-1, [1, 2, 4], tile.Key, true, true);
        var retained = tile with { ChildKey = "child", RenderId = "verified-render" };
        Check(DraftImages.Retained([retained], tile.Key, "child")?.RenderId == retained.RenderId &&
            DraftImages.Retained([retained], tile.Key, "other") == null &&
            DraftImages.Retained([retained], sibling.Key, "child") == null &&
            DraftImages.Retained([tile], tile.Key, "") == null &&
            DraftImages.Retained(null, tile.Key, "child") == null,
            "Only retain a verified recent thumbnail for the same button and image child");
        DraftImages.Confirmation? since = null;
        Check(DraftImages.Provisional(null, [tile], false, 0, ref since) &&
            DraftImages.Provisional([tile], [tile], false, 250, ref since) &&
            DraftImages.Provisional([tile], [tile, sibling], false, 330, ref since) &&
            DraftImages.Provisional([tile, sibling], [tile, sibling], false, 700, ref since) &&
            DraftImages.Provisional([tile, sibling], [tile, sibling], false, 1500, ref since) &&
            !DraftImages.Provisional([tile, sibling], [tile, sibling], false, 1550, ref since),
            "A first read missing one button cannot evict it while the strip is rebuilding");
        Check(DraftImages.Provisional([tile, sibling], [tile], true, 1800, ref since) &&
            DraftImages.Provisional([tile], [tile], true, 3200, ref since) &&
            DraftImages.Provisional([tile], [tile], false, 3400, ref since) &&
            DraftImages.Provisional([tile], [tile], false, 4100, ref since) &&
            !DraftImages.Provisional([tile], [tile], false, 4800, ref since) &&
            DraftImages.Provisional([tile], [changed], false, 5000, ref since) &&
            DraftImages.Provisional([changed], [tile], false, 6000, ref since) &&
            DraftImages.Provisional([tile], [tile], false, 6650, ref since) &&
            !DraftImages.Provisional([tile], [tile], false, 7300, ref since),
            "A partial scan restarts confirmation and a transient pixel change cannot evict a cached detail");
        Check(DraftImages.Provisional([tile], [], false, 7500, ref since) &&
            DraftImages.Provisional([], [], false, 8100, ref since) &&
            !DraftImages.Provisional([], [], false, 8700, ref since),
            "Publish a confirmed deletion only after the empty strip settles");
        Check(DraftImages.Provisional(null, [], false, 9000, ref since) &&
            DraftImages.Provisional([], [], false, 9400, ref since) &&
            DraftImages.Provisional([], [], false, 11400, ref since) &&
            DraftImages.Provisional([], [], false, 12000, ref since) &&
            DraftImages.Provisional([], [], true, 12400, ref since) && since == null &&
            DraftImages.Provisional([], [], false, 12700, ref since) &&
            DraftImages.Provisional([], [], false, 13300, ref since) &&
            !DraftImages.Provisional([], [], false, 13900, ref since),
            "An interrupted or stalled UIA scan cannot complete a pending deletion");
        DraftImages.PendingChange? pending = null;
        Check(DraftImages.ConfirmLoss(null, [], ref pending) &&
            !DraftImages.ConfirmLoss(null, [], ref pending, true) &&
            DraftImages.ConfirmLoss(null, [tile], ref pending, true) && pending == null &&
            !DraftImages.ConfirmLoss(null, [], ref pending, true) &&
            DraftImages.ConfirmLoss(null, [], ref pending, true) && pending == null,
            "Only negotiated cache peers wait for a confirmed empty first strip, never for a visible picture");
        static JsonElement Publish(DraftImages.PinnedCache? enabled, TargetInfo target,
            DraftImages.Tile[] images, bool pinned = true, bool actions = true)
        {
            var stamp = new DraftImages.Stamp("L", Fields.Token(), Fields.Token(), 0, pinned ? Fields.Token() : "");
            return JsonSerializer.SerializeToElement(DraftImages.Frame(stamp, target, images, actions, enabled,
                _ => "", out _));
        }
        static JsonElement First(JsonElement frame) => frame.GetProperty("images")[0];
        static bool Valid(string id) => id.Length == 32 && id.All(char.IsAsciiHexDigitLower);
        static bool Omitted(JsonElement frame) => !frame.TryGetProperty("composerId", out _) &&
            !frame.TryGetProperty("pinnedPartial", out _) && !First(frame).TryGetProperty("detailId", out _) &&
            !First(frame).TryGetProperty("slotId", out _) && !First(frame).TryGetProperty("renderId", out _);
        var current = new DraftImages.Stamp("L", Fields.Token(), Fields.Token(), 0, Fields.Token());
        var incomplete = JsonSerializer.SerializeToElement(DraftImages.Frame(current, editor, [tile], true,
            cache, _ => "", out string partialDigest, partial: true));
        var complete = JsonSerializer.SerializeToElement(DraftImages.Frame(current, editor, [tile], true,
            cache, _ => "", out string fullDigest));
        var legacy = JsonSerializer.SerializeToElement(DraftImages.Frame(current, editor, [tile], true,
            null, _ => "", out _, partial: true));
        Check(incomplete.Flag("pinnedPartial") && !complete.TryGetProperty("pinnedPartial", out _) &&
            partialDigest != fullDigest && First(incomplete).Str("detailId") == First(complete).Str("detailId") &&
            Omitted(legacy), "Complete an identical partial strip without changing its image or breaking legacy peers");
        var first = Publish(cache, editor, [tile, sibling]);
        string composer = first.Str("composerId"), detail = First(first).Str("detailId");
        string slot = First(first).Str("slotId");
        var tinted = First(Publish(cache, editor, [changed]));
        string rendering = Guid.NewGuid().ToString("N");
        var tagged = tile with { RenderId = rendering };
        var pair = First(Publish(cache, editor, [tagged]));
        Check(pair.Str("renderId") == rendering && pair.Str("detailId") == detail &&
            tagged.Id("ticket") == tile.Id("ticket") && Omitted(Publish(null, editor, [tagged])),
            "A rendering group is optional, negotiated and cannot change an action or exact detail ID");
        Check(Valid(slot) && slot != detail && slot != First(first).Str("imageId") &&
            first.GetProperty("images")[1].Str("slotId") != slot &&
            tinted.Str("slotId") == slot && tinted.Str("detailId") != detail,
            "A changed button image retains only the slot, never authorization to restore the detail");
        Check(Valid(composer) && Valid(detail) && composer != detail &&
            First(first).Str("imageId") == tile.Id(first.Str("id")) && First(first).Str("imageId") != detail &&
            first.GetProperty("images")[1].Str("detailId") != detail &&
            !first.GetRawText().Contains("local") && Publish(cache, editor, []).Str("composerId") == composer,
            "Opaque cache labels distinguish duplicate buttons, including an empty strip for cache eviction");
        foreach (var key in new[] { "41/500/501/local-view/42.910.3/chat", "41/600/501/local-view/42.910.2/chat",
            "42/500/501/local-view/42.910.2/chat", "41/500/501/local-view/chat" })
        {
            var other = Publish(cache, editor with { Key = key }, [tile]);
            Check(other.Str("composerId") != composer && First(other).Str("detailId") != detail &&
                First(other).Str("slotId") != slot,
                "Separate processes, windows, editor controls and unknown key shapes");
        }
        var back = Publish(cache, editor with { Key = "41/500/541/local-other/42.910.2/chat",
            Snapshot = new("other text", 5, 5) }, [tile]);
        Check(back.Str("composerId") == composer && First(back).Str("detailId") == detail &&
            First(back).Str("slotId") == slot &&
            back.Str("pinnedScope") != first.Str("pinnedScope") && back.Str("id") != first.Str("id") &&
            First(back).Str("imageId") != First(first).Str("imageId"),
            "Only cache labels survive returning to a verified composer with a new focus ticket");
        var renewed = Publish(Negotiate(ready), editor, [tile]);
        Check(renewed.Str("composerId") != composer && First(renewed).Str("detailId") != detail &&
            First(renewed).Str("slotId") != slot &&
            First(Publish(cache, editor, [changed])).Str("detailId") != detail,
            "Every ready and every changed thumbnail yields new cache labels");
        Check(Omitted(Publish(null, editor, [tile])) && Omitted(Publish(cache, editor, [tile], actions: false)) &&
            Omitted(Publish(cache, editor, [tile], pinned: false)) &&
            Omitted(Publish(cache, editor with { Mixed = true, Snapshot = new("\uFFFC", 1, 1) },
                [new DraftImages.Tile(0, [1], "", false, true)], pinned: false)),
            "Legacy and inline image frames omit cache fields entirely");
        Console.WriteLine("Per-subscription cache labels and fresh focus-bound action IDs OK");
    }

    private static void PickerHandoff()
    {
        var editor = new TargetInfo("41/500/501/view/42.91/chat", "text", true, new("x", 1, 1), Chat: true);
        var other = editor with { Key = "41/500/501/view/42.92/chat" };
        var files = new FileTarget();
        string location = editor.Key + "/draft", key = files.Offer("device", location);
        string marker = Guid.NewGuid().ToString("D"), first = Fields.Token(), next = Fields.Token();
        JsonElement Idle(string id, string lease, string fileKey) =>
            JsonSerializer.SerializeToElement(new { type = "idle", picker = id, lease, fileKey });
        static DraftImages.PinnedCache? Ready(string lease) => DraftImages.PinnedCache.Negotiate(
            JsonSerializer.SerializeToElement(new { type = "ready", lease, pinnedCache = true }), true, true);
        static string? Sample(DraftImages.PinnedCache cache, string composer, byte[] pixels, bool remember) =>
            cache.Render(composer, "button", "image", new(32, 32, pixels), () => true, remember);
        var idle = Idle(marker, first, key);
        var handoff = new ReceiverSession.PickerHandoff();
        var cache = Ready(first)!;
        var tile = new DraftImages.Tile(-1, [1, 2], "button", true, true, "digest") { ChildKey = "image" };
        cache.Remember(editor.Key, [tile]);
        cache.Remember(other.Key, [tile]);
        string composer = cache.Composer(editor.Key), second = cache.Composer(other.Key);
        byte[] pixels = Enumerable.Repeat((byte)120, 32 * 32 * 3).ToArray();
        byte[] foreign = pixels.ToArray();
        string? render = Sample(cache, composer, pixels, true);
        Sample(cache, second, foreign, true);
        var old = new DraftImages.Stamp(first, Fields.Token(), Fields.Token(), 4, Fields.Token());
        handoff.Pause(idle, first, key, editor, cache, 10);
        files.Suspend("device");
        Check(handoff.WaitMilliseconds(10) == 180000 && handoff.WaitMilliseconds(180009) == 1 &&
            pixels[0] == 120 && foreign.All(b => b == 0) &&
            cache.Reference(composer, tile.Key, tile.ChildKey).Expected == "digest" &&
            cache.Reference(second, tile.Key, tile.ChildKey).Expected == null,
            "Keep only the original composer during the three-minute picker window");
        var fresh = Ready(next);
        var resumed = handoff.Resume(marker, next, files.Offer("device", location),
            editor with { Snapshot = new("xy", 2, 2) }, ref fresh, 180009);
        var stamp = new DraftImages.Stamp(next, Fields.Token(), Fields.Token(), 0, Fields.Token());
        Check(resumed == marker && fresh != null && fresh.Composer(editor.Key) == composer &&
            fresh.Detail(composer, tile) == cache.Detail(composer, tile) &&
            render != null && Sample(fresh, composer, pixels.ToArray(), false) == render &&
            !old.Matches(stamp) && tile.Id(old.Ticket) != tile.Id(stamp.Ticket),
            "Only the display cache survives a valid picker return; action tickets are distinct");
        var replay = Ready(next);
        Check(handoff.Resume(marker, next, key, editor, ref replay, 180009) == null && replay != cache,
            "A picker return can only be used once");
        cache.ClearRenders();

        void Reject(JsonElement request, TargetInfo? before, TargetInfo? after, string? token,
            string lease, string field, int elapsed = 1, bool enabled = true)
        {
            var previous = Ready(first)!;
            byte[] original = Enumerable.Repeat((byte)71, 32 * 32 * 3).ToArray();
            Sample(previous, previous.Composer(editor.Key), original, true);
            handoff.Pause(request, first, key, before, previous, 0);
            var expected = enabled ? Ready(lease) : null;
            var actual = expected;
            Check(handoff.Resume(token, lease, field, after, ref actual, elapsed) == null &&
                actual == expected && original.All(b => b == 0) &&
                handoff.Resume(marker, next, key, editor, ref actual, elapsed) == null,
                "Reject and erase failed picker handoffs without granting a later retry");
        }
        Reject(Idle("bad", first, key), editor, editor, "bad", next, key);
        Reject(Idle(marker, next, key), editor, editor, marker, next, key);
        Reject(Idle(marker, first, "wrong"), editor, editor, marker, next, key);
        Reject(idle, editor, editor, null, next, key);
        Reject(idle, editor, editor, Guid.NewGuid().ToString("D"), next, key);
        Reject(idle, editor, editor, marker, first, key);
        Reject(idle, editor, editor, marker, next, key, 180000);
        Reject(idle, editor, editor, marker, next, key, enabled: false);
        Reject(idle, editor, editor, marker, next, files.Offer("another", location));
        foreach (var invalid in new TargetInfo?[] { null, other, editor with { Snapshot = null },
            editor with { Kind = "password" }, editor with { Kind = "pin" }, editor with { Chat = false },
            editor with { Mixed = true }, editor with { Snapshot = new("", 1, 1) } })
        {
            Reject(idle, invalid, editor, marker, next, key);
            Reject(idle, editor, invalid, marker, next, key);
        }
        var timed = Ready(first)!;
        byte[] held = Enumerable.Repeat((byte)40, 32 * 32 * 3).ToArray();
        Sample(timed, timed.Composer(editor.Key), held, true);
        handoff.Pause(idle, first, key, editor, timed, 0);
        Check(handoff.WaitMilliseconds(180000) == Timeout.Infinite && held.All(b => b == 0),
            "Release suspended samples on deadline even without a new subscription");
        Console.WriteLine("Single-use picker cache, scope, fresh tickets, expiry and rejection paths OK");
    }

    private static void PinnedPixels()
    {
        var image = new System.Windows.Rect(12, 12, 122, 122);
        var button = new System.Windows.Rect(17, 12, 117, 122);
        var tile = new System.Windows.Rect(12, 8, 122, 122);
        var inside = PinnedBounds.Interior(image, button, tile);
        Check(!inside.IsEmpty && image.Contains(inside) && button.Contains(inside) && tile.Contains(inside),
            "The one-pixel margin must stay inside every verified rectangle");

        const int side = 118;
        static BitmapSource Sample(int scene, int dx, int dy, int change = 0)
        {
            var pixels = new byte[side * side * 4];
            for (int y = 0; y < side; y++)
            for (int x = 0; x < side; x++)
            for (int channel = 0; channel < 3; channel++)
            {
                int a = x + dx, b = y + dy;
                byte value = (byte)(scene switch
                {
                    0 => (a / 11 + b / 15) % 2 == 0 ? a * 3 + 80 + channel * 25 : b * 5 + channel * 57,
                    1 => (a-66)*(a-66) + (b-71)*(b-71) < 1000 ? 230 - channel * 22 : 253,
                    2 => (a * 3169 + b * 353 + channel * 101) ^ (a * b * 233),
                    3 => (int)(110 + 50 * Math.Sin(a * .12) + 55 * Math.Cos(b * .05 + channel * .6)),
                    _ => a * 2 // ambiguous vertical offset
                });
                if (change == 1 && x == 25 && y == 25 && channel == 0) value ^= 1;
                if (change == 2 && x > 102 && y < 12) value = 20;
                if (change == 3) value = (byte)(value * .99);
                if (change == 4 && x < 3) value = 90;
                if (change == 5 && x is > 38 and < 44 && y is > 34 and < 41) value ^= 255;
                pixels[(y * side + x) * 4 + channel] = value;
            }
            return BitmapSource.Create(side, side, 96, 96, System.Windows.Media.PixelFormats.Bgr32, null, pixels, side * 4);
        }
        for (int scene = 0; scene < 4; scene++)
        {
            var first = new DraftImages.Alignment(null);
            var center = VisibleTile.Align(Sample(scene, 0, 0), first);
            var jpeg = VisibleTile.Encode(center, pinned: true)!;
            Check(center.PixelWidth == side - 2 && center.PixelHeight == side - 2 && first.Found != null,
                "Initial thumbnail leaves one pixel of in-bounds alignment space");
            for (int dx = -1; dx <= 1; dx++)
            for (int dy = -1; dy <= 1; dy++)
            {
                if (dx == 0 && dy == 0) continue;
                var match = new DraftImages.Alignment(first.Found);
                var aligned = VisibleTile.Align(Sample(scene, dx, dy), match);
                Check(match.Exact && jpeg.SequenceEqual(VisibleTile.Encode(aligned, pinned: true)!),
                    "A unique exact one-pixel move must preserve raw bytes and encoded thumbnail");
                for (int change = 1; change <= 5; change++)
                {
                    var changed = new DraftImages.Alignment(first.Found);
                    VisibleTile.Align(Sample(scene, dx, dy, change), changed);
                    Check(!changed.Exact, "Never approximate a changed pixel, icon, tint, edge or image region");
                }
            }
            var far = new DraftImages.Alignment(first.Found);
            VisibleTile.Align(Sample(scene, 2, 0), far);
            Check(!far.Exact, "Never extend alignment beyond one physical pixel");
        }
        var stripes = new DraftImages.Alignment(null);
        VisibleTile.Align(Sample(4, 0, 0), stripes);
        var ambiguous = new DraftImages.Alignment(stripes.Found);
        VisibleTile.Align(Sample(4, 1, 0), ambiguous);
        Check(!ambiguous.Exact, "Do not choose among multiple shifted matches");

        static DraftImages.PinnedCache Ready() => DraftImages.PinnedCache.Negotiate(
            JsonSerializer.SerializeToElement(new { type = "ready", lease = "L", pinnedCache = true }), true, true)!;
        var cache = Ready();
        var sample = new DraftImages.Tile(-1, [1], "button", true, true, stripes.Found);
        var other = new DraftImages.Tile(-1, [1], "button", true, true, ambiguous.Found);
        cache.Remember("A", [sample]);
        Check(cache.Reference(cache.Composer("A"), "button").Expected == stripes.Found &&
            cache.Reference(cache.Composer("A"), "other").Expected == null &&
            cache.Reference(cache.Composer("A"), "button", "different-child").Expected == null &&
            cache.Reference(cache.Composer("B"), "button").Expected == null &&
            Ready().Reference(cache.Composer("A"), "button").Expected == null &&
            sample.Id("ticket") != other.Id("ticket") && cache.Detail("A", sample) != cache.Detail("A", other),
            "Bind raw pixels to the ready, editor and button, even when JPEG bytes are identical");
        Console.WriteLine("Exact alignment for 32 one-pixel moves, 160 modified images and ambiguous offsets OK");
    }

    private static void PinnedRepaints()
    {
        const int n = 179;
        static DraftImages.Raster Sample(int core = 0, int delta = 1, int edge = 0, int border = 1, int dx = 0)
        {
            var rgb = new byte[n * n * 3];
            for (int y = 0; y < n; y++)
            for (int x = 0; x < n; x++)
            for (int c = 0; c < 3; c++)
                rgb[(y*n+x)*3+c] = (byte)(40 + ((x + dx)*37 + y*17 + c*23) % 160);
            for (int i = 0; i < core; i++) rgb[(n*80 + 64)*3+i] += (byte)delta;
            for (int i = 0; i < edge; i++) rgb[(n*4 + 6)*3+i] += (byte)border;
            return new DraftImages.Raster(n, n, rgb);
        }
        static DraftImages.Raster Small(int changed = 0, int delta = 1)
        {
            const int size = 118;
            var rgb = new byte[size * size * 3];
            new Random(118).NextBytes(rgb);
            for (int i = 0; i < changed; i++)
            {
                int x = 53 + i * 35 / 12, y = 35 + i * 39 / 12;
                int index = (y * size + x) * 3 + i % 3;
                rgb[index] = (byte)(rgb[index] + (rgb[index] < 128 ? delta : -delta));
            }
            return new DraftImages.Raster(size, size, rgb);
        }
        static DraftImages.Raster Scattered(int total, int core, string side = "both",
            int patchWidth = 0, int patchHeight = 0, int delta = 1)
        {
            const int size = 118;
            var rgb = new byte[size * size * 3];
            new Random(118).NextBytes(rgb);
            void Change(int x, int y, int c, int by)
            {
                int index = (y * size + x) * 3 + c;
                rgb[index] = (byte)(rgb[index] + (rgb[index] < 128 ? by : -by));
            }
            for (int i = 0; i < total; i++)
            {
                bool inside = i < core;
                int k = inside ? i : i - core;
                int x = inside ? 13 + k * 7 % 9 : 1 + k * 5 % 12;
                int y = inside ? 13 + k * 17 % 92 : 1 + k * 17 % 116;
                if (side is "right" or "bottom" || side == "both" && k % 2 == 1) x = 117 - x;
                if (side is "top" or "bottom") (x, y) = (y, x);
                Change(x, y, k % 3, 1);
            }
            for (int y = 0; y < patchHeight; y++)
            for (int x = 0; x < patchWidth; x++) Change(49 + x, 49 + y, 0, delta);
            return new DraftImages.Raster(size, size, rgb);
        }
        var baseline = Sample();
        Check(baseline.Repaint(Sample(16)) && baseline.Repaint(Sample(3, 2, 59, 7)) &&
            baseline.Repaint(Sample(1, 1, 71, 17)) && baseline.Repaint(Sample(3, 1, 59, 7, 1)),
            "Accept tiny fixed-reference color changes and a unique one-pixel offset");
        Check(!baseline.Repaint(Sample(1, 3)) && !baseline.Repaint(Sample(43)) &&
            !baseline.Repaint(Sample(edge: 1, border: 21)) && !baseline.Repaint(Sample(edge: 100)) &&
            !baseline.Repaint(new DraftImages.Raster(178, 179, new byte[178 * 179 * 3])),
            "Reject a changed interior, significant overlay or different dimensions");
        var cache = DraftImages.PinnedCache.Negotiate(JsonSerializer.SerializeToElement(
            new { type = "ready", lease = "L", pinnedCache = true }), true, true)!;
        string? SmallRender(DraftImages.Raster raster, bool remember = false) =>
            cache.Render(cache.Composer("small"), "button", "child", raster, () => true, remember);
        var small = SmallRender(Small(), true);
        Check(small != null && SmallRender(Small(13)) == small && SmallRender(Small(14)) == null &&
            SmallRender(Small(1, 3)) == null,
            "A localized 118px viewer repaint accepts 13 one-level changes, not 14 or a larger color change");
        Check(SmallRender(Scattered(157, 70)) == small && SmallRender(Scattered(145, 58)) == small &&
            new[] { "left", "right", "top", "bottom" }.All(side => SmallRender(Scattered(144, 57, side)) == small),
            "Sparse one-level rounding can span both edges or just one long strip of a 118px tile");
        Check(SmallRender(Scattered(157, 70, "left", 1, 1, 2)) == null &&
            SmallRender(Scattered(157, 70, "left", 3, 3)) == null &&
            SmallRender(Scattered(157, 70, "left", 8, 1)) == null &&
            SmallRender(Scattered(157, 70, "left", 1, 8)) == null &&
            SmallRender(Scattered(127, 127)) == null && SmallRender(Scattered(150, 0)) == null &&
            SmallRender(Scattered(243, 120)) == null,
            "A block, streak, larger difference or over-budget core, edge or total invalidates scattered rounding");
        string? Render(DraftImages.Raster pixels, string key = "A", string child = "I", string field = "one")
            => cache.Render(cache.Composer(field), key, child, pixels, () => true);
        string? Closed(DraftImages.Raster pixels, string child = "I", string field = "one")
            => cache.Render(cache.Composer(field), "A", child, pixels, () => true, remember: false);
        Check(Closed(Sample()) == null, "Closing a viewer cannot learn a new reference");
        var first = Render(baseline);
        Check(first != null && Closed(Sample(edge: 9, border: 7)) == first &&
            Closed(Sample(edge: 9, border: 27)) == null && Closed(Sample(1, 3)) == null &&
            Closed(Sample(), child: "other") == null && Closed(Sample(), field: "other") == null &&
            Closed(Sample(1, 3)) == null,
            "After a successful read only the verified child can match a fixed rendering, never a new sample");
        Check(first is { Length: 32 } && first.All(char.IsAsciiHexDigitLower) &&
            Render(Sample(16, 1)) == first && Render(Sample(16, 2)) == first &&
            Render(Sample(16, 3)) != first && Render(Sample(16, 4)) != first &&
            Render(Sample(1, 1, 71, 17)) == first,
            "Never accumulate small changes or lose the first reference during a hover");
        static DraftImages.Tile Tile(string digest = "raw", byte jpeg = 1, string child = "I") =>
            new(-1, [jpeg], "A", true, true, digest) { ChildKey = child };
        string? Display(DraftImages.Tile tile, int delta = 9) =>
            cache.Render(cache.Composer("one"), "A", "I", Sample(16, delta), () => true, display: tile);
        var fallback = Display(Tile());
        var ambiguous = Display(Tile("between"), 1);
        Check(fallback is { Length: 32 } && fallback.All(char.IsAsciiHexDigitLower) && fallback != first &&
            Display(Tile()) == fallback && Display(Tile("changed")) != fallback && Display(Tile(jpeg: 2)) != fallback &&
            Display(Tile(child: "other")) == null && Display(Tile("")) == null &&
            ambiguous != null && ambiguous != first && ambiguous != fallback &&
            Closed(Sample(16, 9)) == null && Closed(Sample(16, 1)) == null && Closed(Sample()) == first &&
            Tile().Id("grant") == (Tile() with { RenderId = fallback }).Id("grant"),
            "Full or ambiguous reference slots get exact display labels without authorizing an operation");
        Check(Render(Sample(), child: "") == null && Render(Sample(), child: "other") != first &&
            Render(Sample(), key: "other") != first && Render(Sample(), field: "other") != first &&
            cache.Render("one", "A", "I", Sample(), () => false) == null,
            "Require a live verified image child, button and composer");
        cache.ClearRenders();
        Check(Closed(Sample()) == null && Render(Sample()) != first,
            "Forget rendering references on password, idle or a new subscription");
        Console.WriteLine("Cache-only color tolerances, drift prevention, identity boundaries and cleanup OK");
    }

    private static void AutomationRanges()
    {
        const string note = "甲😀BC\n乙DEF";
        Check(AutomationEdit.Snapshot(note, "甲", "😀BC\n乙D", "EF", true) == new TextSnapshot(note, 1, 8),
            "Chromium multi-paragraph selection");
        Check(AutomationEdit.Snapshot(note, note, "", "", true) == new TextSnapshot(note, 10, 10),
            "Chromium trailing caret");
        Check(AutomationEdit.Snapshot("\n", "", "", "\n", true) == new TextSnapshot("", 0, 0),
            "Empty ProseMirror placeholder");
        Check(AutomationEdit.Snapshot("\n", "", "", "\n", false) == new TextSnapshot("\n", 0, 0),
            "QT newline is data");
        Check(AutomationEdit.Snapshot(note, "甲😀BC\n", "", "\n乙DEF", true) == null &&
              AutomationEdit.Snapshot(note, "", "错", note[1..], true) == null &&
              AutomationEdit.Snapshot(note, note[..2], "", note[2..], true) == null,
            "Reject stale, ambiguous and invalid UIA ranges");
        Console.WriteLine("UI Automation text and cursor mapping OK");
    }

    private static void Editors()
    {
        // Use hidden test controls. Do not examine or focus any existing windows.
        nint library = NativeLibrary.Load(Path.Combine(Environment.SystemDirectory, "msftedit.dll"));
        try
        {
            foreach (string cls in new[] { "Edit", "RichEdit50W" })
            {
                bool rich = cls == "RichEdit50W";
                // ES_MULTILINE | ES_AUTOVSCROLL so the test field can accept more than one page.
                nint field = CreateWindowEx(0, cls, "", 4 | 0x40, 0, 0, 180, 90, 0, 0, 0, 0);
                Check(field != 0, "Create hidden test field");
                try
                {
                    const string note = "中文😊\n明天";
                    Check(NativeEdit.Replace(field, note), "Insert Unicode");
                    Check(NativeEdit.Select(field, rich, note, 7, 2), "Reverse selection");
                    Check(NativeEdit.Snapshot(field, rich) == new TextSnapshot(note, 2, 7), "Implicit end marker");
                    Check(NativeEdit.Replace(field, "写字") &&
                          NativeEdit.Snapshot(field, rich) == new TextSnapshot("中文写字", 4, 4), "Replace selection");
                    string paste = string.Concat(Enumerable.Repeat("汉😀\n\n\t段落", 512));
                    Check(NativeEdit.Select(field, rich, "中文写字", 3, 1) && NativeEdit.Replace(field, paste),
                        $"Long {cls} replacement");
                    var actual = NativeEdit.Snapshot(field, rich);
                    Check(actual == new TextSnapshot("中" + paste + "字", paste.Length + 1, paste.Length + 1),
                        $"Long {cls} readback (length={actual?.Text.Length}, caret={actual?.Head})");
                }
                finally { DestroyWindow(field); }
                var password = CreateWindowEx(0, cls, "sample", 0x20, 0, 0, 80, 40, 0, 0, 0, 0);
                Check(password != 0, "Create password field");
                try { Check(NativeEdit.Snapshot(password, rich) == null, "Do not mirror password"); }
                finally { DestroyWindow(password); }
            }
        }
        finally { NativeLibrary.Free(library); }
        Console.WriteLine("Edit and RichEdit selections and passwords OK");
    }

    private static void MixedContent()
    {
        const string note = "甲🌱\uFFFC\uFFFC\n乙";
        var raw = new TextSnapshot(note, 4, 3);
        Check(AutomationEdit.Snapshot(note, "甲🌱", "\uFFFC", "\uFFFC\n乙", false) ==
            new TextSnapshot(note, 3, 4), "Qt inline objects each occupy one UTF-16 unit");
        var field = new TargetInfo("field", "text", true, raw, true, true);
        Check(ReceiverSession.ForPeer(field, true, true) == field &&
              ReceiverSession.ForPeer(field, true, false) is { Mixed: false, Snapshot: null } &&
              ReceiverSession.ForPeer(field, false, true) is { Mixed: false, Snapshot: null } &&
              ReceiverSession.ForPeer(field with { Kind = "password" }, true, true) is { Mixed: false, Snapshot: null },
              "Mixed fields require permission and negotiated support");
        var plain = new TextSnapshot("甲乙", 1, 1);
        Check(ReceiverSession.ForPeer(field with { Snapshot = plain }, true, false) ==
            (field with { Mixed = false, Snapshot = plain }), "Plain chat still works with old phones");
        var excessive = new TextSnapshot(new string('\uFFFC', MixedDraft.MaxObjects + 1), 0, 0);
        Check(ReceiverSession.ForPeer(field with { Snapshot = excessive }, true, true)?.Snapshot == null,
            "Respect receiver object limit");
        Check(MixedDraft.Allows(raw, 3, 4, "") && MixedDraft.Allows(raw, 3, 4, "替换") &&
              MixedDraft.Allows(raw, 0, 1, "新") && !MixedDraft.Allows(raw, 4, 5, "") &&
              !MixedDraft.Allows(raw, 3, 5, "") && !MixedDraft.Allows(raw, 3, 4, "\uFFFC") &&
              !MixedDraft.Allows(raw with { Anchor = 3 }, 3, 4, ""), "Only explicitly selected objects can be replaced");
        var draft = new MixedDraft();
        var a = new TextSnapshot("甲\uFFFC乙", 2, 2);
        var pair = new TextSnapshot("甲\uFFFC\uFFFC乙", 3, 3);
        void Verify(TextSnapshot state, params (int pos, string transfer)[] expected)
        {
            var m = Json(draft.Mirror(state, "epoch", 3));
            var entries = m.GetProperty("objects").EnumerateArray().Select(x => (x.Num("pos"), x.Str("transfer")));
            Check(m.Flag("mixed") && m.Str("text") == state.Text && m.Num("anchor") == state.Anchor &&
                m.Num("head") == state.Head && m.Str("epoch") == "epoch" && m.Num("revision") == 3 &&
                entries.OrderBy(x => x.Item1).SequenceEqual(expected), "Verified object links and cursor");
        }
        draft.Observe(plain, a, "one");
        Verify(a, (1, "one"));
        draft.Observe(a, pair, "two");
        Verify(pair, (1, "one"), (2, "two"));
        var selected = pair with { Anchor = 2, Head = 1 };
        draft.Observe(pair, selected, null);
        Verify(selected, (1, "one"), (2, "two"));
        draft.Patched(selected, a);
        Verify(a, (1, "two"));
        var shifted = new TextSnapshot("🌱甲\uFFFC乙", 2, 2);
        draft.Patched(a, shifted);
        Verify(shifted, (3, "two"));
        draft.Observe(shifted, a, null);
        Verify(a); // external edit
        draft.Observe(plain, a with { Anchor = 0, Head = 0 }, "wrong-caret");
        Verify(a);
        draft.Observe(plain, pair, "too-many");
        Verify(pair);
        draft.Observe(plain, a, "one");
        draft.Observe(a with { Anchor = 1 }, a, "ambiguous");
        Verify(a);
        draft.Observe(plain, a, "one");
        draft.Clear();
        Verify(a);
        Console.WriteLine("Mixed draft capability, selected-object edits and verified thumbnails OK");
    }

    private static void InlinePictureBounds()
    {
        var editor = new System.Windows.Rect(0, 0, 380, 210);
        var glyph = new System.Windows.Rect(30, 95, 12, 15);
        static bool Picture(System.Windows.Point p) => p.X is >= 22 and < 150 && p.Y is >= 9 and < 120;
        int calls = 0;
        var found = InlineBounds.Measure(editor, glyph, p => { calls++; return Picture(p); });
        Check(found == new System.Windows.Rect(24, 11, 124, 107) && calls <= 50,
            "Locate Qt image cell by exact offset with bounded probes, excluding neighboring text");
        Check(InlineBounds.Measure(editor, new System.Windows.Rect(120, 50, 0, 0), Picture) == found,
            "Point seed locates the same cell when Qt omits the glyph rectangle");
        Check(InlineBounds.Measure(editor, glyph, p => p.X is >= 22 and < 150, true) ==
                new System.Windows.Rect(24, 2, 124, 206) &&
              InlineBounds.Measure(editor, glyph, _ => true, true) == null,
            "Allow only the confirmed visible slice of a tall scrolled picture");
        Check(InlineBounds.Measure(editor, glyph, _ => false) == null &&
              InlineBounds.Measure(editor, glyph, _ => true) == null &&
              InlineBounds.Measure(editor, glyph, p => p.X >= 22 && p.Y is >= 9 and < 120) == null &&
              InlineBounds.Measure(editor, glyph, p => Picture(p) && p.X + p.Y > 40) == null &&
              InlineBounds.Measure(editor, glyph, glyph.Contains) == null,
            "Reject missing, ambiguous, clipped, irregular and character-only hits");
        Console.WriteLine("Inline preview layout boundaries OK");
    }

    private static void FilePicker()
    {
        var target = new FileTarget();
        string first = target.Offer("phone", "editor1");
        target.Suspend("phone");
        Check(first.Length > 0 && first == target.Offer("phone", "editor1"), "Same picker after idle");
        Check(first != target.Offer("other", "editor1"), "Picker peer changed");
        string second = target.Offer("phone", "editor1");
        Check(second != target.Offer("phone", "editor2"), "Picker target changed");
        Check(target.Offer("phone", null) == "", "Focus lost");
        Check(second != target.Offer("phone", "editor1"), "Stale picker");
        Console.WriteLine("File selection scope OK");
    }

    private static JsonElement Json(object value) => JsonSerializer.SerializeToElement(value);

    private static void ChatFiles()
    {
        Check(FocusEditor.IsChat("Weixin", "Qt", "mmui::ChatInputField") &&
              FocusEditor.IsChat("Codex", "Chrome", "ProseMirror ProseMirror-focused") &&
              FocusEditor.IsChat("ChatGPT", "Chrome", "ProseMirror"), "Recognize chat composer");
        Check(!FocusEditor.IsChat("Weixin", "Qt", "mmui::XValidatorTextEdit") &&
              !FocusEditor.IsChat("Chrome", "Chrome", "ProseMirror"), "Exclude searches and other applications");
        var target = new TargetInfo("same", "text", true, null, true);
        var previous = JsonSerializer.Deserialize<Preferences>("{\"ReceiveFiles\":false}")!;
        Check(ReceiverSession.FileMode(target, true, true, previous.ReceiveFiles, previous.ChatAttachments) == "draft",
            "Old default cannot disable the chat composer");
        Check(ReceiverSession.FileMode(target, true, false, false, true) == "save" &&
              ReceiverSession.FileMode(target, true, true, true, false) == "save" &&
              ReceiverSession.FileMode(target with { Chat = false }, true, true, false, true) == "" &&
              ReceiverSession.FileMode(target, true, true, false, false) == "" &&
              ReceiverSession.FileMode(target, false, true, true, true) == "", "Files policy and legacy peer");
        foreach (var kind in new[] { "password", "pin", "number" })
            Check(ReceiverSession.FileMode(target with { Kind = kind }, true, true, true, true) == "", "Protected field");
        foreach (var name in new[] { "a.LNK", "program.exe", "x.pdf:ads", "NUL.pdf", @"..\test.jpg" })
            Check(!DraftFiles.Allowed(name), "Unsafe drops");
        Check(DraftFiles.Allowed("照片.jpg") && DraftFiles.Allowed("附件.zip"), "Supported drops");
        foreach (var draft in new[] { true, false })
        {
            var offer = Json(new { type = "fileOffer", name = "测试.png", transfer = "t", size = 3, draft });
            var frames = new List<JsonElement>();
            using var incoming = new IncomingFile("field", offer, frame => { frames.Add(Json(frame)); return true; });
            int delivered = 0;
            string Accept(ReceivedFile file, bool requested)
            {
                delivered++;
                Check(requested == draft && file.Name == "测试.png" && file.Data.SequenceEqual(new byte[] {1,2,3}), "File integrity");
                return requested ? "draft" : "stored";
            }
            Check(!incoming.Handle(offer, Accept) && !incoming.Handle(Json(new { type = "fileBlock", offset = 0,
                transfer = "t", data = "AQID" }), Accept) && delivered == 0, "Only stage on completion");
            Check(incoming.Handle(Json(new { type = "fileBlock", offset = 3, transfer = "t", data = "" }), Accept) &&
                delivered == 1 && frames.Last().Str("result") == (draft ? "draft" : "stored"), "Draft vs manual");
        }
        Console.WriteLine("Attachment permissions, old settings, file safety and completion OK");
    }

    private static void Patches()
    {
        static void RoundTrip(TextSnapshot before, TextSnapshot after, int a, int b, string inserted)
        {
            var (start, end, text) = Fields.Delta(before, after);
            Check((start, end, text) == (a, b, inserted), "Unexpected delta");
            var patch = Json(new { start, end, text, anchor = after.Anchor, head = after.Head, cs = -1, ce = -1 });
            Check(before.Patched(patch) == after, "Patch round trip");
        }
        var source = new TextSnapshot("甲😀乙", 0, 0);
        RoundTrip(source, new("甲😁乙", 3, 3), 1, 3, "😁");
        RoundTrip(source, new("甲😀乙", 3, 1), 0, 0, "");
        RoundTrip(new("甲😀乙", 3, 1), new("甲乙", 1, 1), 1, 3, "");
        RoundTrip(new("哈哈哈", 1, 1), new("哈哈哈哈", 2, 2), 1, 1, "哈");
        RoundTrip(new("", 0, 0), new("👩🏽‍💻\n汉", 9, 9), 0, 0, "👩🏽‍💻\n汉");

        static JsonElement Patch(int start, int end, int anchor = 0, int head = 0, int cs = -1, int ce = -1) =>
            Json(new { start, end, text = "", anchor, head, cs, ce });
        foreach (var bad in new[] { Patch(-1, 0), Patch(3, 1), Patch(0, 5), Patch(2, 3), Patch(1, 2),
                     Patch(0, 0, 2), Patch(0, 0, 1, 5), Patch(0, 0, cs: 2, ce: 3), Patch(0, 0, cs: 1, ce: 1) })
            Check(source.Patched(bad) == null, "Malformed UTF-16 boundary or span");
        Check(!"\ud800".Fits() && !"\0".Fits() && !new string('汉', Fields.MaxBytes / 3 + 1).Fits(), "Text limits");
        var full = new TextSnapshot(new string('a', Fields.MaxBytes), 0, 0);
        Check(full.Valid() && full.Patched(Json(new { start = 0, end = 0, text = "x", anchor = 1, head = 1 })) == null,
            "Result size limit");
        Console.WriteLine("Unicode, selections, composition and size limits OK");
    }

    private static void LiveComposition()
    {
        var before = new TextSnapshot("甲旧乙", 2, 1);
        var field = new TargetInfo("field", "text", true, before, Chat: true, ShiftEnter: true);
        foreach (string scope in new[] { "", "strip" })
        {
            var mirror = Json(ReceiverSession.PlainMirror(field, "epoch", 0, scope));
            Check(mirror.Flag("liveComposition") && mirror.Str("pinnedScope") == scope &&
                mirror.Str("epoch") == "epoch" && mirror.Num("anchor") == 2 && mirror.Num("head") == 1,
                "Live composition belongs to the complete plain mirror");
        }
        foreach (var unsupported in new[] { field with { Kind = "password" }, field with { Kind = "pin" },
                     field with { Kind = "number" }, field with { Mixed = true },
                     ReceiverSession.ForPeer(field, false, true)!,
                     ReceiverSession.ForPeer(field with { Snapshot = before with { Head = -1 } }, true, true)! })
            Check(!ReceiverSession.LiveComposition(unsupported), "Ineligible mirror advertised a preview");

        var current = before;
        foreach (string phrase in new[] { "明天", "明天去公元", "明天去公园", "明天去公园。" })
        {
            int caret = 1 + phrase.Length;
            var patch = Json(new { start = 1, end = current.Text.Length - 1, text = phrase,
                anchor = caret, head = caret, cs = 1, ce = caret });
            var next = current.Patched(patch);
            Check(next == new TextSnapshot("甲" + phrase + "乙", caret, caret) &&
                !ReceiverSession.PastePatch(patch, current, next!), "In-place speech revision");
            current = next!;
        }
        Check(current.Patched(Json(new { start = 0, end = 0, text = "", anchor = current.Anchor,
            head = current.Head, cs = -1, ce = -1 })) == current, "Confirmation duplicated the hypothesis");
        Check(current.Patched(Json(new { start = 1, end = current.Head, text = "旧", anchor = 2,
            head = 1, cs = -1, ce = -1 })) == before, "Cancellation must restore the original selection");
        Console.WriteLine("Live composition eligibility, corrections, confirmation and cancellation OK");
    }

    private static void TextPaste()
    {
        foreach (var text in new[] { "甲\n乙", "甲\t乙", "\n\n\t缩进\n", new string('中', 255) + "😀",
                     new string('a', 256), new string('字', 4096), new string('x', Fields.MaxBytes) })
        {
            var payload = ClipboardFile.TextPayload(text);
            Check(payload != null && System.Text.Encoding.Unicode.GetString(payload) ==
                text.Replace("\n", "\r\n") + "\0", "Complete Unicode clipboard data");
            var before = new TextSnapshot("😀", 2, 0);
            var patch = Json(new { start = 0, end = 2, text, anchor = text.Length, head = text.Length, paste = true,
                cs = -1, ce = -1 });
            Check(before.Patched(patch) is { } result && ReceiverSession.PastePatch(patch, before, result),
                "Paste replaces current reversed selection");
        }
        foreach (var bad in new[] { "", "a\0", "\r", "\b", "\u001b", "\ud800", new string('汉', Fields.MaxBytes / 3 + 1) })
            Check(ClipboardFile.TextPayload(bad) == null, "Reject invalid text before opening clipboard");
        var prior = new TextSnapshot("ab", 1, 1);
        var next = new TextSnapshot("a多\n行b", 4, 4);
        foreach (var patch in new[] {
            Json(new { start = 1, end = 1, text = "多\n行", cs = -1, ce = -1 }),
            Json(new { start = 1, end = 1, text = "多\n行", paste = true }),
            Json(new { start = 1, end = 1, text = "多\n行", paste = "true", cs = -1, ce = -1 }),
            Json(new { start = 1, end = 1, text = "多\n行", paste = true, lineKey = "ticket", cs = -1, ce = -1 }),
            Json(new { start = 1, end = 1, text = "多\n行", paste = true, cs = 1, ce = 4 }),
            Json(new { start = 0, end = 1, text = "a多\n行", paste = true, cs = -1, ce = -1 }) })
            Check(!ReceiverSession.PastePatch(patch, prior, next), "No clipboard for unmarked or unrelated edits");
        int probes = 0;
        Check(!ClipboardFile.TryPasteText(0, "撤销", () => { probes++; return false; }) && probes == 1,
            "Cancelled before clipboard access");
        Console.WriteLine("Long Unicode paste, multiline, tab and explicit selection guards OK");
    }

    private static void Sender()
    {
        var sent = new List<JsonElement>();
        var input = new InputSession(body => { sent.Add(Json(body)); return true; });
        input.Resume(true);
        string lease = sent.Single().Str("lease");
        Check(lease.Ticket() && sent[0].Flag("mirror") && !input.Ready, "Subscribe without target");
        Check(sent[0].Flag("secretKeys") && !input.Edit("escape"), "Secret controls require a live target");
        var mirror = new { text = "甲😀乙", anchor = 3, head = 1, epoch = "one", revision = 4 };
        var initial = Json(new { type = "target", lease, id = "field", kind = "text", mirror });
        input.Receive(initial);
        Check(!input.SecretKeys && !input.Edit("enter"), "No secret controls on ordinary fields");
        var after = new TextSnapshot("甲九乙", 2, 2);
        Check(input.Change(after) && sent[^1].Num("seq") == 1 && sent[^1].Num("revision") == 4 &&
            sent[^1].Str("epoch") == "one", "First patch");
        Check(input.Change(after) && sent.Count == 2, "No echo");
        input.Receive(Json(new { type = "state", lease = "stale", id = "field", mirror }));
        input.Receive(Json(new { type = "state", lease, id = "other", mirror }));
        Check(input.Snapshot == after, "Ignore stale subscription and wrong target");
        Check(input.Change(after with { Head = 1 }) && sent[^1].Num("revision") == 5 && sent[^1].Num("seq") == 2,
            "Predicted revision");
        input.Receive(Json(new { type = "target", lease, id = "field", kind = "text" }));
        Check(input.Snapshot == null && input.Edit("left") && sent[^1].Num("seq") == 3, "Keep seq on same target");
        foreach (string kind in new[] { "password", "pin" })
        {
            input.Receive(Json(new { type = "target", lease, id = kind, kind, mirror, fileKey = "f", relay = true }));
            Check(input.Secret && input.Snapshot == null && input.FileKey == "" && !input.Relay && !input.Change(after),
                "No shared text or files in secret field");
            Check(!input.Edit("backspace", count: 257) && input.Edit("backspace") && sent[^1].Num("seq") == 1,
                "Reset seq for new target");
            Check(!input.SecretKeys && !input.Edit("enter") && !input.Edit("escape"), "No controls for older peers");
            input.Receive(Json(new { type = "target", lease, id = kind, kind, secretKeys = true, mirror }));
            Check(input.SecretKeys && input.Snapshot == null && !input.Edit("enter", "x") &&
                !input.Edit("enter", count: 2) && !input.Edit("escape", select: true), "Only unmodified secret controls");
            Check(input.Edit("enter") && sent[^1].Str("kind") == "enter" && sent[^1].Num("seq") == 2 &&
                input.Edit("escape") && sent[^1].Str("kind") == "escape" && sent[^1].Num("seq") == 3 &&
                sent[^1].Str("text") == "" && sent[^1].Str("id") == kind, "Secret control sequence");
        }
        input.Pause();
        Check(!input.SecretKeys && !input.Edit("escape"), "Idle clears secret controls");
        Check(!input.Ready && !input.Edit("left") && sent[^1].Str("type") == "idle", "Background pause");
        input.Resume(false);
        input.Receive(initial);
        Check(!input.Ready, "Ignore previous foreground lease");
        lease = sent[^1].Str("lease");
        input.Receive(Json(new { type = "target", lease, id = "field", kind = "text", mirror }));
        Check(input.Ready && input.Snapshot == null && input.Edit("right") && sent[^1].Num("seq") == 1,
            "Local mirror opt-out");
        input.Receive(Json(new { type = "target", lease }));
        Check(!input.Ready && !input.Edit("left"), "Receiver lost focus");
        Console.WriteLine("Foreground leases, revisions, secret fields and edit sequence OK");
    }

    private static void Codes(string folder)
    {
        const string client = "948fe603f61dc036b5c596dc09fe3ce3f3d30dc90f024c85f3c82db2ccab679d";
        const string server = "b3eacd33433b31b5252351032c9b3e7a2e7aa7738d5decdf0dd6c62680853c06";
        static string Nonce(string value) => string.Concat(Enumerable.Repeat(value, 32));
        Check(Wire.PairCode(client, server, Nonce("01"), Nonce("02")) == "247196", "Android pairing vector");
        string uri = $"inputlink://pair/1/192.168.1.23/41337/{server}";
        var peer = Pairing.Parse(uri);
        Check(peer is { Id: server, Host: "192.168.1.23", Port: 41337 }, "Android QR vector");
        Check(Pairing.UriFor(server, "192.168.1.23", 41337) == uri, "QR serialization");
        foreach (string host in new[] { "127.0.0.1", "localhost", "010.0.0.1", "224.0.0.1", "1.1.1.1", "::1" })
            Check(Pairing.Parse(uri.Replace("192.168.1.23", host)) == null, "Invalid QR host");
        foreach (string bad in new[] { uri + "/", uri[..^1], uri.Replace(server, server.ToUpperInvariant()),
                     uri.Replace("41337", "0"), uri.Replace("41337", "65536"), uri.Replace("/1/", "/2/") })
            Check(Pairing.Parse(bad) == null, "Invalid QR payload");
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(Pairing.Qr(uri)));
        string path = Path.Combine(folder, "pair.png");
        using (var output = File.Create(path)) encoder.Save(output);
        Check(Pairing.FromImage(path) == peer, "QR image round trip");
        Console.WriteLine("Android pairing vector, address rules and QR image round trip OK");
    }

    private enum Mode { New, Known, Forgotten, Declined, WrongId, Self }

    private static async Task Transport(string folder)
    {
        string first = Path.Combine(folder, "first");
        using var a = new Wire(first);
        using var b = new Wire(Path.Combine(folder, "second"));
        using var reopened = new Wire(first);
        Check(a.Id == reopened.Id && a.Id != b.Id, "DPAPI identity persistence");
        await Exchange(a, b, Mode.New);
        await Exchange(b, reopened, Mode.Known);
        await Exchange(a, b, Mode.Forgotten);
        await Exchange(b, a, Mode.Declined);
        await Exchange(a, b, Mode.WrongId);
        await Exchange(a, reopened, Mode.Self);
    }

    private static async Task Exchange(Wire client, Wire server, Mode mode)
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(20));
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        using var outgoing = new TcpClient();
        await outgoing.ConnectAsync((IPEndPoint)listener.LocalEndpoint, timeout.Token);
        using var incoming = await listener.AcceptTcpClientAsync(timeout.Token);
        var received = new[] { new TaskCompletionSource<JsonElement>(TaskCreationOptions.RunContinuationsAsynchronously),
                               new TaskCompletionSource<JsonElement>(TaskCreationOptions.RunContinuationsAsynchronously) };
        var codes = new string?[2];
        int connections = 0;
        string sample = string.Concat(Enumerable.Repeat("中文😀", 5000));
        async Task Run(Wire wire, TcpClient socket, bool listen)
        {
            int side = listen ? 1 : 0;
            string? pin = listen ? null : mode == Mode.WrongId ? new string('0', 64) : server.Id;
            try
            {
                await wire.RunAsync(socket, listen, pin, listen ? "接\n\u202e收" : "输入",
                    _ => mode == Mode.Known || (mode == Mode.Forgotten && !listen),
                    async (_, _, code, token) =>
                    {
                        codes[side] = code;
                        if (mode != Mode.Declined) return true;
                        if (listen) await Task.Delay(Timeout.Infinite, token);
                        return false;
                    },
                    (id, name) =>
                    {
                        Interlocked.Increment(ref connections);
                        Check(id == (listen ? client.Id : server.Id), "Peer fingerprint");
                        Check(name == (listen ? "输入" : "接收"), "Device name filtering");
                        Check(wire.Send(new { type = "test", text = sample, from = wire.Id }), "Enqueue on connect");
                    },
                    frame => { received[side].TrySetResult(frame); return Task.CompletedTask; }, timeout.Token);
            }
            finally { socket.Close(); }
        }

        Check(!client.Send(new { }), "Reject offline payload");
        Task tx = Run(client, outgoing, false), rx = Run(server, incoming, true);
        Task ended = Task.WhenAll(tx, rx);
        try
        {
            if (mode is Mode.Declined or Mode.WrongId or Mode.Self)
            {
                await ended.WaitAsync(TimeSpan.FromSeconds(6)).ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
                Check(ended.IsCompleted && connections == 0, "Rejected connection reached editor or hung");
                Check((codes[0] != null) == (mode == Mode.Declined), "Unexpected approval prompt");
            }
            else
            {
                Task both = Task.WhenAll(received[0].Task, received[1].Task);
                Check(await Task.WhenAny(both, tx, rx).WaitAsync(timeout.Token) == both, "Missing frame");
                var atClient = await received[0].Task;
                var atServer = await received[1].Task;
                Check(atClient.Str("from") == server.Id && atServer.Str("from") == client.Id &&
                    atClient.Str("text") == sample && atServer.Str("text") == sample, "Large Unicode frames");
                Check(codes[0] == codes[1] && (codes[0] == null) == (mode == Mode.Known), "Pair approval");
                if (mode == Mode.Known)
                {
                    await Task.Delay(10_000, timeout.Token); // Longer than the 9 second read timeout.
                    Check(!tx.IsCompleted && !rx.IsCompleted, "Idle heartbeat");
                }
            }
        }
        finally
        {
            timeout.Cancel();
            await ended.ConfigureAwait(ConfigureAwaitOptions.SuppressThrowing);
        }
        Check(!client.Send(new { }) && !server.Send(new { }), "Discard disconnected queue");
        Console.WriteLine($"Loopback mTLS {mode} OK");
    }
}
