using System.Collections.Concurrent;

namespace InputLink;

// One MTA worker owns the editor and serializes focus observations with incoming edits.
internal sealed class ReceiverSession : IDisposable
{
    private readonly BlockingCollection<(JsonElement Message, long ReceivedAt, int Session)> inbox = new(96);
    private readonly CancellationTokenSource stop = new();
    private readonly bool mirror;
    private readonly nint owner;
    private sealed record Policy(bool Store, bool Paste);
    private volatile Policy policy;
    private string fileMode = "";
    private bool desktopDraft, wantMixed;
    private bool wantImages, imageActions, pinnedImages;
    private string pinnedScope = "";
    // A handoff lives only on this authenticated connection. It can carry
    // display references across one system picker, never an editing ticket.
    private DraftImages.PinnedCache? pinnedCache;
    private readonly DraftImages.DiskConflicts diskConflicts = new();
    private readonly PickerHandoff picker = new();
    private readonly HashSet<string> imageRequests = [];
    private readonly HashSet<string> pageRequests = [];
    private readonly DraftImages previews;
    private readonly MixedDraft draft = new();
    private TextSnapshot? offeredAt;
    private int subscription;
    private int activeSubscription, sessionGeneration;
    private bool composing;
    private readonly ShortcutSession shortcuts;
    private readonly MouseSession mouse;
    private readonly PointerOverlay pointer;
    internal DesktopSession Desktop { get; }
    private readonly object desktopFocus = new();
    private bool noEditor;

    private MouseScreen? DesktopScreen(string requestedLease, string id)
    {
        // Wait only on the video worker. A failed or stalled UIA probe stops video
        // without disabling mouse control for applications that lack UIA support.
        if (!Monitor.TryEnter(desktopFocus, 130)) return null;
        try { return noEditor ? mouse.DesktopScreen(requestedLease, id) : null; }
        finally { Monitor.Exit(desktopFocus); }
    }
    private readonly Func<object, bool> send;
    private readonly Action<string> notice;
    private readonly Action<ReceivedFile> delivered;
    private string lease = "", ticket = "", epoch = "", fileKey = "";
    private readonly FileTarget fileTarget;
    private readonly string peer;
    private bool wantMirror, relay;
    private int seq, revision;
    private TargetInfo? current;
    private IncomingFile? incoming;

    public ReceiverSession(bool mirror, bool files, bool chatFiles, nint owner,
        FileTarget fileTarget, string peer, Func<object, bool> send,
        Action<string> notice, Action<ReceivedFile> delivered, Wire wire, Action desktopChanged,
        Func<PointerSettings> pointerSettings)
    {
        this.fileTarget = fileTarget;
        this.peer = peer;
        this.mirror = mirror;
        this.owner = owner;
        policy = new Policy(files, chatFiles);
        this.send = send;
        previews = new DraftImages(stop.Token, send, fileTarget);
        this.notice = notice;
        this.delivered = delivered;
        bool Live() => !stop.IsCancellationRequested && Volatile.Read(ref activeSubscription) == Volatile.Read(ref subscription);
        shortcuts = new ShortcutSession(ProbeShortcut, NativeEdit.SendShortcut, send, Live);
        pointer = new PointerOverlay(pointerSettings);
        mouse = new MouseSession(() => NativeEdit.ProbeMouse(owner, Volatile.Read(ref sessionGeneration)),
            target => NativeEdit.MouseCurrent(target, Volatile.Read(ref sessionGeneration)),
            NativeEdit.MouseAllowed, NativeEdit.SendMouse, send, Live, () => Environment.TickCount64,
            NativeEdit.ReadMousePosition, NativeEdit.PositionMouse, NativeEdit.ReadMouseWindows,
            new MouseIconCache(NativeEdit.VisibleWindowIcon, MouseTaskbar.Read, () => Environment.TickCount64),
            pointer.Post);
        Desktop = new DesktopSession(wire, peer, send, DesktopScreen, desktopChanged);
        mouse.DesktopInvalidated = Desktop.Cancel;
        Microsoft.Win32.SystemEvents.SessionSwitch += SessionChanged;
        Microsoft.Win32.SystemEvents.DisplaySettingsChanged += DisplayChanged;
        Task.Factory.StartNew(Run, CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
    }

    public void ConfigureFiles(bool store, bool paste) => policy = new Policy(store, paste);
    public bool Post(JsonElement message)
    {
        if (message.Str("type") is "ready" or "idle")
        {
            Interlocked.Increment(ref subscription);
            mouse.Interrupt();
            previews.Reset();
        }
        else if (message.Str("type") == "desktop" && !message.Flag("start"))
            Desktop.Receive(message); // interrupt even if the editor worker is inside UIA
        return !stop.IsCancellationRequested &&
            inbox.TryAdd((message, Environment.TickCount64, Volatile.Read(ref sessionGeneration)));
    }
    private void SessionChanged(object sender, Microsoft.Win32.SessionSwitchEventArgs args)
    {
        pointer.SessionChanged();
        Desktop.Configure(null);
        Interlocked.Increment(ref sessionGeneration);
        mouse.Interrupt();
    }
    private void DisplayChanged(object? sender, EventArgs args)
    {
        pointer.Post(null);
        Desktop.Configure(null);
    }

    private ShortcutFocus? ProbeShortcut()
    {
        int generation = Volatile.Read(ref sessionGeneration);
        var focus = ShortcutFocus.Probe(generation);
        return generation == Volatile.Read(ref sessionGeneration) ? focus : null;
    }

    private TargetInfo? ProbeSecret(FocusEditor editor)
    {
        int generation = Volatile.Read(ref sessionGeneration);
        var field = editor.ProbeSecret(generation);
        return generation == Volatile.Read(ref sessionGeneration) ? field : null;
    }

    public void Dispose()
    {
        stop.Cancel();
        mouse.Interrupt();
        pointer.Dispose();
        Microsoft.Win32.SystemEvents.SessionSwitch -= SessionChanged;
        Microsoft.Win32.SystemEvents.DisplaySettingsChanged -= DisplayChanged;
        fileTarget.Suspend(peer);
    }

    internal sealed class PickerHandoff
    {
        private sealed record Saved(string Marker, string Lease, string FileKey, string Composer,
            DraftImages.PinnedCache Cache, long Deadline)
        {
            public override string ToString() => nameof(Saved);
        }
        private Saved? saved;

        private static bool Eligible(TargetInfo? target) =>
            target is { Chat: true, Mixed: false, Kind: "text", Snapshot: { } value } && value.Valid();

        // The receiver worker calls this before discarding the old foreground
        // state. Never probe the desktop in response to an idle.
        internal void Pause(JsonElement idle, string lease, string fileKey, TargetInfo? current,
            DraftImages.PinnedCache? cache, long now)
        {
            Clear();
            string marker = idle.Str("picker");
            if (cache == null || idle.Str("type") != "idle" || !lease.Ticket() || idle.Str("lease") != lease ||
                !fileKey.Ticket() || idle.Str("fileKey") != fileKey || !Eligible(current) ||
                !Guid.TryParseExact(marker, "D", out var id) || id == Guid.Empty || marker != id.ToString("D"))
            {
                cache?.ClearRenders();
                return;
            }
            var composer = cache.Composer(current!.Key);
            cache.KeepOnly(composer);
            saved = new(marker, lease, fileKey, composer, cache, now + 180_000);
        }

        // Consume on the first ready, including a failed or incomplete
        // target read. The ordinary file and capability checks run first.
        internal string? Resume(string? marker, string lease, string fileKey, TargetInfo? next,
            ref DraftImages.PinnedCache? fresh, long now)
        {
            var prior = saved;
            saved = null;
            if (prior == null) return null;
            if (fresh != null && fresh.SourceCache == prior.Cache.SourceCache &&
                fresh.SourceIdentity == prior.Cache.SourceIdentity &&
                fresh.DiskCache == prior.Cache.DiskCache &&
                fresh.PinnedStrip == prior.Cache.PinnedStrip &&
                now < prior.Deadline && marker == prior.Marker &&
                lease.Ticket() && lease != prior.Lease && fileKey == prior.FileKey && Eligible(next) &&
                prior.Cache.Composer(next!.Key) == prior.Composer)
            {
                fresh = prior.Cache;
                return prior.Marker;
            }
            prior.Cache.ClearRenders();
            return null;
        }

        internal int WaitMilliseconds(long now)
        {
            if (saved == null) return Timeout.Infinite;
            if (saved.Deadline > now) return (int)(saved.Deadline - now);
            Clear();
            return Timeout.Infinite;
        }

        internal void Clear()
        {
            saved?.Cache.ClearRenders();
            saved = null;
        }
    }

    private void Run()
    {
        try
        {
            using var editor = new FocusEditor(stop.Token);
            while (!stop.IsCancellationRequested)
            {
                int wait = lease == "" ? picker.WaitMilliseconds(Environment.TickCount64) :
                    mouse.PositionPending ? 16 : 130;
                if (inbox.TryTake(out var queued, wait, stop.Token))
                {
                    if (stop.IsCancellationRequested) break;
                    var msg = queued.Message;
                    if (msg.Str("type") is "ready" or "idle")
                    {
                        activeSubscription++;
                        // Post cancelled existing reads. Also cancel any scan
                        // scheduled by the last edit while this was queued.
                        previews.Reset();
                        bool idle = msg.Str("type") == "idle";
                        if (idle)
                        {
                            bool allowed = policy.Paste && fileMode == "draft" && pinnedScope != "" && incoming == null;
                            picker.Pause(msg, lease, fileKey, allowed ? current : null, pinnedCache, Environment.TickCount64);
                        }
                        else pinnedCache?.ClearRenders();
                        string requested = msg.Str("lease");
                        lease = !idle && requested.Ticket() ? requested : "";
                        shortcuts.Subscribe(msg, lease);
                        mouse.Subscribe(msg, lease);
                        Desktop.Subscribe(lease, msg.Flag("mouse") && msg.Flag("mouseMap") && msg.Flag("desktopVideo"));
                        wantMirror = mirror && msg.Flag("mirror");
                        wantMixed = wantMirror && msg.Flag("mixed");
                        wantImages = wantMixed && msg.Flag("draftImages");
                        imageActions = wantImages && msg.Flag("imageActions");
                        pinnedImages = wantImages && msg.Flag("pinnedImages");
                        pinnedCache = DraftImages.PinnedCache.Negotiate(msg, pinnedImages, imageActions, diskConflicts);
                        relay = msg.Flag("relay");
                        desktopDraft = msg.Flag("desktopDraft");
                        Reset();
                        if (lease != "") Refresh(editor, force: true, pickerMarker: msg.Str("picker"));
                        else
                        {
                            if (!idle) picker.Clear();
                            fileTarget.Suspend(peer);
                            notice("输入端已暂停，等待回到前台");
                        }
                    }
                    else if (lease != "" && msg.Str("type") == "desktop")
                    {
                        if (msg.Flag("start")) Refresh(editor);
                        Desktop.Receive(msg);
                    }
                    else if (lease != "" && msg.Str("type") == "shortcut")
                    {
                        if (shortcuts.Receive(msg, queued.ReceivedAt, incoming != null)) Refresh(editor);
                        else shortcuts.Refresh(composing, current?.Secret == true);
                    }
                    else if (lease != "" && msg.Str("type") == "mouse")
                    {
                        if (mouse.NeedsRefresh(msg)) Refresh(editor);
                        if (mouse.Receive(msg, queued.ReceivedAt) && Desktop.Streaming &&
                            msg.Str("kind") is "leftDown" or "leftUp" or "rightDown" or "rightUp")
                            Refresh(editor);
                    }
                    else if (lease != "") Apply(editor, msg, queued.ReceivedAt, queued.Session);
                    else picker.Clear();
                }
                else if (mouse.PositionPending) mouse.PollPosition();
                else if (lease != "")
                {
                    Refresh(editor);
                    if (incoming?.Expired == true) CancelFile();
                }
            }
        }
        catch (OperationCanceledException) { }
        catch (Exception)
        {
            if (!stop.IsCancellationRequested)
            {
                shortcuts.Revoke();
                send(new { type = "target", lease });
                notice("已暂停接收，请重新连接");
            }
        }
        finally { mouse.Dispose(); Reset(); picker.Clear(); pinnedCache?.ClearRenders(); pinnedCache = null; }
    }

    private void CancelFile()
    {
        offeredAt = null;
        if (incoming == null) return;
        incoming.Dispose();
        incoming = null;
    }

    private void Reset()
    {
        previews.Reset();
        CancelFile();
        draft.Clear();
        imageRequests.Clear();
        pageRequests.Clear();
        current = null;
        composing = false;
        ticket = epoch = pinnedScope = "";
        fileMode = fileKey = "";
        seq = revision = 0;
    }

    private TargetInfo? Read(FocusEditor editor)
    {
        if (stop.IsCancellationRequested) return null;
        var next = ForPeer(editor.Probe(wantMirror), wantMirror, wantMixed);
        if (shortcuts.SecretKeys && next is { Secret: true } && ProbeSecret(editor) is { } verified &&
            verified.Key == next.Key && verified.Kind == next.Kind) return verified;
        return next;
    }

    internal static TargetInfo? ForPeer(TargetInfo? target, bool mirror, bool mixed)
    {
        if (target == null) return null;
        if (!mirror || target.Kind is "password" or "pin" || target.Snapshot?.Valid() != true)
            return target with { Snapshot = null, Mixed = false };
        if (target.Mixed)
        {
            // Keep peers which cannot render embedded objects in segment mode.
            int limit = mixed ? MixedDraft.MaxObjects : 0;
            foreach (char c in target.Snapshot.Text)
                if (c == '\uFFFC' && --limit < 0) return target with { Snapshot = null, Mixed = false };
            if (!mixed) return target with { Mixed = false };
        }
        return target;
    }

    internal static string FileMode(TargetInfo? target, bool relay, bool understandsDraft, bool store, bool paste)
    {
        if (!relay || target is not { Kind: "text" }) return "";
        if (paste && target.Chat) return understandsDraft ? "draft" : "save";
        return store ? "save" : "";
    }

    // A Windows preview is a checked document patch, never a segment-mode
    // compose command. Re-announce the capability on each new mirror epoch.
    internal static bool LiveComposition(TargetInfo target) =>
        target is { Kind: "text", Mixed: false, Snapshot: not null };

    internal static object PlainMirror(TargetInfo target, string epoch, int revision, string pinnedScope)
    {
        var s = target.Snapshot!;
        var liveComposition = LiveComposition(target);
        return pinnedScope != "" ? new { text = s.Text, anchor = s.Anchor, head = s.Head,
            epoch, revision, pinnedScope, liveComposition }
            : new { text = s.Text, anchor = s.Anchor, head = s.Head, epoch, revision, liveComposition };
    }

    private void Refresh(FocusEditor editor, bool force = false, bool correct = false, string? pastedImage = null,
        string? verifiedEditor = null, string? previewId = null, string? pickerMarker = null)
    {
        TargetInfo? next;
        lock (desktopFocus)
        {
            noEditor = false;
            next = Read(editor);
            noEditor = next == null && !editor.ProbeUnavailable;
        }
        if (stop.IsCancellationRequested) return;
        var previous = current;
        var permissions = policy;
        string mode = FileMode(next, relay, desktopDraft, permissions.Store, permissions.Paste);
        bool changed = force || previous?.Key != next?.Key || previous?.Kind != next?.Kind
            || previous?.SecretGeneration != next?.SecretGeneration
            || previous?.Multiline != next?.Multiline || previous?.ShiftEnter != next?.ShiftEnter || mode != fileMode;
        // Keyboard focus may change even if both text targets are null.
        if (changed || correct || previous?.Snapshot != next?.Snapshot) composing = false;
        bool wasMouse = mouse.Active;
        mouse.Refresh(next != null);
        shortcuts.Refresh(composing, next?.Secret == true);
        string waiting = mouse.Active ? "鼠标控制中 · 点进输入框即可打字" : "已连接，请点进电脑上的输入框";
        if (!changed && !correct && previous == next && pastedImage == null)
        {
            if (next == null && wasMouse != mouse.Active) notice(waiting);
            ObserveImages(next);
            return;
        }
        // The attachment strip belongs to the editor, not to a particular
        // caret or paragraph. Losing the readable editor ends this scope.
        bool independent = pinnedImages && next is { Chat: true, Mixed: false, Kind: "text", Snapshot: not null };
        if (!independent)
        {
            pinnedScope = "";
            previews.Reset();
        }
        if (changed)
        {
            Reset();
            if (next != null) ticket = Fields.Token();
            fileMode = mode;
            fileKey = fileTarget.Offer(peer, mode != "" ? next!.Key + "/" + mode : null);
        }
        else if (previous is { Mixed: true, Snapshot: { } before } &&
            next is { Mixed: true, Snapshot: { } after })
            draft.Observe(before, after, pastedImage);
        else draft.Clear();
        current = next;
        if (independent && pinnedScope == "") pinnedScope = Fields.Token();
        string? resumed = force ? picker.Resume(pickerMarker, lease, fileKey,
            independent && mode == "draft" ? next : null, ref pinnedCache, Environment.TickCount64) : null;
        if (next == null)
        {
            send(new { type = "target", lease });
            notice(waiting);
            return;
        }
        epoch = Fields.Token();
        revision = 0;
        var body = new Dictionary<string, object> {
            ["type"] = changed ? "target" : "state", ["lease"] = lease, ["id"] = ticket
        };
        if (changed)
        {
            body["kind"] = next.Kind;
            if (resumed != null) body["picker"] = resumed;
            // The viewer may return to a different Chromium child HWND.
            // Always renew action and file tickets. Only the explicitly
            // reverified read may keep its open dialog through that renewal.
            if (independent && pinnedCache != null && previewId != null && next.Key == verifiedEditor &&
                previous?.Key != next.Key && previous?.Snapshot?.Text == next.Snapshot?.Text)
                body["resumePreview"] = previewId;
            body["multiline"] = next.Multiline;
            if (shortcuts.OffersLine(next)) body["shiftEnter"] = true;
            if (shortcuts.OffersSecret(next)) body["secretKeys"] = true;
            body["preview"] = false;
            body["action"] = "none";
            if (fileKey != "")
            {
                body["fileKey"] = fileKey;
                body["relay"] = true;
                body["desktopFiles"] = fileMode;
                body["accept"] = Array.Empty<string>();
            }
        }
        if (next.Snapshot is { } s)
            body["mirror"] = next.Mixed ? draft.Mirror(s, epoch, revision)
                : PlainMirror(next, epoch, revision, pinnedScope);
        send(body);
        ObserveImages(next);
        if (changed || (previous?.Snapshot == null) != (next.Snapshot == null))
            notice(next.Kind is "password" or "pin" ? "密码输入 · 仅接收新内容" :
                next.Snapshot != null ? "同步编辑中 · 正文与选区已共享" :
                wantMirror ? "本段输入 · 无法核对完整正文或选区" : "本段输入 · 请在两端开启同步编辑");
    }

    private void ObserveImages(TargetInfo? next) => previews.Observe(next, wantImages && incoming == null,
        lease, ticket, epoch, revision, imageActions, fileKey, draft, pinnedScope, pinnedCache);

    private void ImageAction(FocusEditor editor, JsonElement msg, bool remove)
    {
        string request = msg.Str("request"), imageId = msg.Str("imageId");
        if (!imageActions || incoming != null || !DraftImages.Eligible(current, true) ||
            msg.Str("lease") != lease || !Guid.TryParseExact(request, "D", out _) ||
            !Guid.TryParseExact(imageId, "N", out _) || imageRequests.Count >= 512 || !imageRequests.Add(request)) return;
        int generation = Volatile.Read(ref subscription);
        bool Live() => !stop.IsCancellationRequested && generation == Volatile.Read(ref subscription) && inbox.Count == 0;
        var tile = previews.Take(msg, lease, ticket, epoch, revision, remove);
        string status = "changed";
        byte[]? data = null;
        if (tile != null && Live())
        {
            nint dpi = DraftImages.SetThreadDpiAwarenessContext(-4);
            try
            {
                if (dpi != 0) (status, data) = editor.Image(current!, tile, remove, Live, pinnedCache);
            }
            catch (Exception) { status = "failed"; }
            finally { if (dpi != 0) DraftImages.SetThreadDpiAwarenessContext(dpi); }
        }
        if (stop.IsCancellationRequested || generation != Volatile.Read(ref subscription)) return;
        send(new { type = "imageResult", lease, id = ticket, epoch = msg.Str("epoch"),
            revision = msg.Num("revision"), request, imageId, status, data });
        if (!remove && tile != null && status == "preview" && data != null && Live())
            Refresh(editor, verifiedEditor: editor.PreservedEditorKey, previewId: imageId);
        else Refresh(editor);
    }

    private void PinnedPage(FocusEditor editor, JsonElement msg)
    {
        if (pinnedCache?.PinnedStrip != true || !imageActions || incoming != null ||
            current is not { Chat: true, Mixed: false, Kind: "text", Snapshot: not null } target ||
            pinnedScope == "" || pageRequests.Count >= 4096) return;
        int generation = Volatile.Read(ref subscription);
        bool Live() => !stop.IsCancellationRequested && generation == Volatile.Read(ref subscription) && inbox.Count == 0;
        if (!Live() || pageRequests.Contains(msg.Str("request"))) return;
        previews.Page(msg, new(lease, ticket, epoch, revision, pinnedScope), (strip, index) =>
        {
            if (!Live() || !pageRequests.Add(msg.Str("request"))) return false;
            nint dpi = DraftImages.SetThreadDpiAwarenessContext(-4);
            try { return dpi != 0 && editor.Reveal(target, strip, index, Live); }
            catch (Exception) { return false; }
            finally { if (dpi != 0) DraftImages.SetThreadDpiAwarenessContext(dpi); }
        });
        if (Live()) Refresh(editor);
    }

    internal static bool TakeEdit(JsonElement msg, string ticket, ref int sequence)
    {
        if (ticket == "" || msg.Str("id") != ticket || msg.Str("type") is not ("edit" or "patch") ||
            sequence == int.MaxValue || msg.Num("seq") != sequence + 1) return false;
        sequence++; // A rejected or interrupted request cannot be replayed.
        return true;
    }

    // A paste is one committed replacement of the current selection. An ordinary
    // text delta (including a composing span) must never use the system clipboard.
    internal static bool PastePatch(JsonElement msg, TextSnapshot before, TextSnapshot after)
    {
        int start = Math.Min(before.Anchor, before.Head);
        return msg.Flag("paste") && !msg.TryGetProperty("lineKey", out _) &&
            msg.Num("cs", -2) == -1 && msg.Num("ce", -2) == -1 && msg.Num("start") == start &&
            msg.Num("end") == Math.Max(before.Anchor, before.Head) &&
            after.Anchor == after.Head && after.Head > start && after.Head == start + msg.Str("text").Length;
    }

    private void Apply(FocusEditor editor, JsonElement msg, long receivedAt, int session)
    {
        string type = msg.Str("type");
        if (current == null || msg.Str("id") != ticket) return;
        if (type == "pinnedPage")
        {
            PinnedPage(editor, msg);
            return;
        }
        if (type is "removeImage" or "viewImage")
        {
            ImageAction(editor, msg, type == "removeImage");
            return;
        }
        if (type.StartsWith("file", StringComparison.Ordinal))
        {
            Refresh(editor);
            if (current == null || msg.Str("id") != ticket || fileKey == "" || stop.IsCancellationRequested) return;
            if (type == "fileOffer" && incoming == null)
            {
                previews.Reset();
                incoming = new IncomingFile(ticket, msg, send,
                    fileMode == "draft" && pinnedScope != "" && pinnedCache?.SourceCache == true);
                offeredAt = current.Mixed ? current.Snapshot : null;
            }
            string key = current.Key;
            string? pastedImage = null;
            int generation = Volatile.Read(ref subscription);
            if (incoming is { } transfer && transfer.Handle(msg, (file, requested) =>
            {
                bool Focused()
                {
                    if (stop.IsCancellationRequested || !policy.Paste ||
                        generation != Volatile.Read(ref subscription) || inbox.Count != 0) return false;
                    if (offeredAt == null) return editor.ChatFocused(key);
                    // If the draft or selection changed during transfer, leave
                    // the attachment available for manual use instead of pasting.
                    return editor.Probe(true) is { Mixed: true } live && live.Key == key &&
                        live.Snapshot == offeredAt && current.Snapshot == offeredAt;
                }
                bool pasted = false;
                if (requested && fileMode == "draft" && Focused())
                {
                    try
                    {
                        bool bySource = pinnedCache?.SourceIdentity == true && !current.Mixed && pinnedScope != "";
                        var pins = imageActions && transfer.ImageTransfer != null && (!bySource || !transfer.PastePixels) &&
                            current is { Mixed: false, Snapshot: not null } ? editor.PinnedKeys(key) : null;
                        string? marker = bySource && transfer.PastePixels ? Fields.Token() : null;
                        string? encodedKey = null;
                        PastedImage.Sample? sample = null;
                        bool? image = (pins != null || bySource) && transfer.PastePixels
                            ? ClipboardFile.TryPasteImage(owner, file.Data, Focused,
                                bySource ? null : bitmap => sample = new(bitmap), marker, value => encodedKey = value)
                            : null;
                        // The attachment picker deliberately pastes a file.
                        // Its real bytes can still be traced to an image tile.
                        if (!bySource && pins != null && transfer.Source != null && !transfer.PastePixels &&
                            ClipboardImage.Decode(file.Data) is { } pixels)
                            sample = new(pixels);
                        // A false return can mean the application has already
                        // consumed Ctrl+V. Never attempt a second paste.
                        pasted = image ?? (DraftFiles.Stage(file) is { } path && Focused() &&
                            ClipboardFile.TryPaste(owner, path, Focused));
                        if (bySource)
                        {
                            if (image == true && marker != null && encodedKey != null &&
                                transfer.Source is { } proof && generation == Volatile.Read(ref subscription) &&
                                !stop.IsCancellationRequested && policy.Paste)
                            {
                                var diskId = pinnedCache!.Register(pinnedCache.Composer(key), marker, encodedKey, proof);
                                transfer.Track(proof, diskId);
                            }
                            else if (pasted && image == null && pins != null && transfer.Source is { } original &&
                                PinnedSource.KeyForFile(file.Data) is { } fileSource && Focused())
                            {
                                pinnedCache!.ExpectFile(pinnedCache.Composer(key), pins, fileSource, original);
                                transfer.Track(original);
                            }
                        }
                        else if (pasted && pins != null && transfer.ImageTransfer is { } fileId && Focused())
                        {
                            var after = editor.PinnedKeys(key);
                            if (sample != null && transfer.Source is { } source && (!transfer.PastePixels || image == true))
                            {
                                if (Focused() && PastedImage.Start(ticket, fileKey, pins, after, source,
                                    sample, Environment.TickCount64) is { } pending)
                                {
                                    previews.Pasted(pending);
                                    transfer.Track(pending);
                                }
                            }
                            else if (after != null && after.Length == pins.Length + 1 && pins.All(after.Contains) &&
                                after.Except(pins).ToArray() is [var added])
                                previews.Pasted(ticket, fileKey, added.Button, fileId);
                        }
                    }
                    catch (Exception) { /* File still available to drag or save. */ }
                }
                if (stop.IsCancellationRequested) return "failed";
                if (pasted && offeredAt != null) pastedImage = transfer.ImageTransfer;
                delivered(file);
                return pasted ? "draft" : "stored";
            }))
            {
                CancelFile();
                // Send the verified state after fileResult, even if the new
                // object looks identical to one that was previously selected.
                if ((pastedImage != null || pinnedScope != "") && generation == Volatile.Read(ref subscription))
                    Refresh(editor, pastedImage: pastedImage);
            }
            return;
        }
        if (!TakeEdit(msg, ticket, ref seq)) return;
        bool Live() => !stop.IsCancellationRequested && activeSubscription == Volatile.Read(ref subscription) &&
            session == Volatile.Read(ref sessionGeneration);
        bool Paste(string value, Func<bool> focused)
        {
            bool Ready() => focused() && Live() && Environment.TickCount64 - receivedAt is >= 0 and < 3000;
            return current is { Kind: "text", Multiline: true } && incoming == null && !composing &&
                ClipboardFile.TryPasteText(owner, value, Ready);
        }
        void Unconfirmed()
        {
            if (Live() && current is { Secret: false })
                send(new { type = "pasteUnconfirmed", lease, id = ticket, seq });
        }
        if (type == "edit" && msg.Str("kind") is "enter" or "escape")
        {
            if (shortcuts.SecretEdit(msg, receivedAt, incoming != null, current, () => ProbeSecret(editor)))
                Refresh(editor);
            return;
        }
        // Presence, including an invalid value, selects the controlled path.
        // No marked request may fall through to regular text or Enter.
        bool marked = msg.TryGetProperty("lineKey", out _);
        bool Line(TextSnapshot? after) => shortcuts.LineBreak(msg, receivedAt, incoming != null, current, after,
            () => editor.Probe(wantMirror), (expected, live) => editor.ConfirmLine(current.Key, expected, live));
        if (type == "patch")
        {
            if (current.Snapshot is not { } before || msg.Str("epoch") != epoch || msg.Num("revision") != revision) return;
            var next = before.Patched(msg);
            bool paste = msg.Flag("paste");
            if (next != null && (!paste || PastePatch(msg, before, next)) &&
                (msg.Num("cs") < 0 || LiveComposition(current)) &&
                (!current.Mixed || MixedDraft.Allows(before, msg.Num("start"), msg.Num("end"), msg.Str("text"))) &&
                Live() && (marked ? Line(next) : editor.Apply(current.Key, before, next, Live, paste ? Paste : null)))
            {
                // Read back the actual state. An independent change will start a new epoch.
                if (current.Mixed) draft.Patched(before, next);
                current = current with { Snapshot = next };
                composing = msg.Num("cs") >= 0;
                revision++;
                Refresh(editor);
            }
            else
            {
                if (paste) Unconfirmed();
                Refresh(editor, correct: true);
            }
            return;
        }
        if (marked)
        {
            bool accepted = Line(null);
            Refresh(editor, correct: !accepted && current.Snapshot != null);
            return;
        }
        string kind = msg.Str("kind"), text = msg.Str("text");
        if (current.Mixed && kind is "commit" or "paste" or "backspace" ||
            kind == "paste" && current.Snapshot != null)
        {
            // A stale segment-mode edit must not bypass the selected-object check.
            if (kind == "paste") Unconfirmed();
            Refresh(editor, correct: true);
            return;
        }
        int count = msg.Num("count", 1);
        bool valid = kind switch
        {
            "commit" or "paste" => text.Length > 0 && text.Fits(),
            "backspace" => count is >= 1 and <= 256,
            "left" or "right" => true,
            "up" or "down" => current.Multiline,
            _ => false
        };
        if (!valid || (kind != "backspace" && count != 1) || stop.IsCancellationRequested) return;
        bool moved = editor.Edit(current.Key, kind, text, count, msg.Flag("select"), Live, Paste);
        if (!moved && kind == "paste") Unconfirmed();
        if (moved && current.Snapshot == null && kind is "left" or "right" or "up" or "down")
            send(new { type = "moved", id = ticket });
        Refresh(editor);
    }
}
