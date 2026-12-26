using System.Collections.Concurrent;

namespace InputLink;

// One MTA worker owns the editor and serializes focus observations with incoming edits.
internal sealed class ReceiverSession : IDisposable
{
    private readonly BlockingCollection<JsonElement> inbox = new(96);
    private readonly CancellationTokenSource stop = new();
    private readonly bool mirror;
    private readonly nint owner;
    private sealed record Policy(bool Store, bool Paste);
    private volatile Policy policy;
    private string fileMode = "";
    private bool desktopDraft;
    private int subscription;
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
        Action<string> notice, Action<ReceivedFile> delivered)
    {
        this.fileTarget = fileTarget;
        this.peer = peer;
        this.mirror = mirror;
        this.owner = owner;
        policy = new Policy(files, chatFiles);
        this.send = send;
        this.notice = notice;
        this.delivered = delivered;
        Task.Factory.StartNew(Run, CancellationToken.None, TaskCreationOptions.LongRunning, TaskScheduler.Default);
    }

    public void ConfigureFiles(bool store, bool paste) => policy = new Policy(store, paste);
    public bool Post(JsonElement message)
    {
        if (message.Str("type") is "ready" or "idle") Interlocked.Increment(ref subscription);
        return !stop.IsCancellationRequested && inbox.TryAdd(message);
    }
    public void Dispose()
    {
        stop.Cancel();
        fileTarget.Suspend(peer);
    }

    private void Run()
    {
        try
        {
            using var editor = new FocusEditor(stop.Token);
            while (!stop.IsCancellationRequested)
            {
                if (inbox.TryTake(out var msg, lease == "" ? -1 : 130, stop.Token))
                {
                    if (stop.IsCancellationRequested) break;
                    if (msg.Str("type") is "ready" or "idle")
                    {
                        string requested = msg.Str("lease");
                        lease = msg.Str("type") == "ready" && requested.Ticket() ? requested : "";
                        wantMirror = mirror && msg.Flag("mirror");
                        relay = msg.Flag("relay");
                        desktopDraft = msg.Flag("desktopDraft");
                        Reset();
                        if (lease != "") Refresh(editor, force: true);
                        else { fileTarget.Suspend(peer); notice("输入端已暂停，等待回到前台"); }
                    }
                    else if (lease != "") Apply(editor, msg);
                }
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
                send(new { type = "target", lease });
                notice("已暂停接收，请重新连接");
            }
        }
        finally { Reset(); }
    }

    private void CancelFile()
    {
        if (incoming == null) return;
        incoming.Dispose();
        incoming = null;
    }

    private void Reset()
    {
        CancelFile();
        current = null;
        ticket = epoch = "";
        fileMode = fileKey = "";
        seq = revision = 0;
    }

    private TargetInfo? Read(FocusEditor editor)
    {
        if (stop.IsCancellationRequested) return null;
        var target = editor.Probe(wantMirror);
        if (target == null) return null;
        if (!wantMirror || target.Kind is "password" or "pin" || target.Snapshot?.Valid() != true)
            target = target with { Snapshot = null };
        return target;
    }

    internal static string FileMode(TargetInfo? target, bool relay, bool understandsDraft, bool store, bool paste)
    {
        if (!relay || target is not { Kind: "text" }) return "";
        if (paste && target.Chat) return understandsDraft ? "draft" : "save";
        return store ? "save" : "";
    }

    private void Refresh(FocusEditor editor, bool force = false, bool correct = false)
    {
        var next = Read(editor);
        if (stop.IsCancellationRequested) return;
        var previous = current;
        var permissions = policy;
        string mode = FileMode(next, relay, desktopDraft, permissions.Store, permissions.Paste);
        bool changed = force || previous?.Key != next?.Key || previous?.Kind != next?.Kind
            || previous?.Multiline != next?.Multiline || mode != fileMode;
        if (!changed && !correct && previous == next) return;
        if (changed)
        {
            Reset();
            if (next != null) ticket = Fields.Token();
            fileMode = mode;
            fileKey = fileTarget.Offer(peer, mode != "" ? next!.Key + "/" + mode : null);
        }
        current = next;
        if (next == null)
        {
            send(new { type = "target", lease });
            notice("已连接，请点进电脑上的输入框");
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
            body["multiline"] = next.Multiline;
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
            body["mirror"] = new { text = s.Text, anchor = s.Anchor, head = s.Head, epoch, revision };
        send(body);
        if (changed || (previous?.Snapshot == null) != (next.Snapshot == null))
            notice(next.Kind is "password" or "pin" ? "密码输入 · 仅接收新内容" :
                next.Snapshot != null ? "同步编辑中 · 正文与选区已共享" :
                wantMirror ? "本段输入 · 无法核对完整正文或选区" : "本段输入 · 请在两端开启同步编辑");
    }

    private void Apply(FocusEditor editor, JsonElement msg)
    {
        string type = msg.Str("type");
        if (current == null || msg.Str("id") != ticket) return;
        if (type.StartsWith("file", StringComparison.Ordinal))
        {
            Refresh(editor);
            if (current == null || msg.Str("id") != ticket || fileKey == "" || stop.IsCancellationRequested) return;
            if (type == "fileOffer" && incoming == null) incoming = new IncomingFile(ticket, msg, send);
            string key = current.Key;
            int generation = Volatile.Read(ref subscription);
            if (incoming?.Handle(msg, (file, requested) =>
            {
                bool Focused() => !stop.IsCancellationRequested && policy.Paste &&
                    generation == Volatile.Read(ref subscription) && inbox.Count == 0 && editor.ChatFocused(key);
                bool pasted = false;
                if (requested && fileMode == "draft" && Focused())
                {
                    try
                    {
                        if (DraftFiles.Stage(file) is { } path && Focused())
                            pasted = ClipboardFile.TryPaste(owner, path, Focused);
                    }
                    catch (Exception) { /* File still available to drag or save. */ }
                }
                if (stop.IsCancellationRequested) return "failed";
                delivered(file);
                return pasted ? "draft" : "stored";
            }) == true) CancelFile();
            return;
        }
        if (type is not ("edit" or "patch") || msg.Num("seq") != seq + 1) return;
        seq++;
        if (type == "patch")
        {
            if (current.Snapshot is not { } before || msg.Str("epoch") != epoch || msg.Num("revision") != revision) return;
            var next = before.Patched(msg);
            if (next != null && !stop.IsCancellationRequested && editor.Apply(current.Key, before, next))
            {
                // Read back the actual state. An independent change will start a new epoch.
                current = current with { Snapshot = next };
                revision++;
                Refresh(editor);
            }
            else Refresh(editor, correct: true);
            return;
        }
        string kind = msg.Str("kind"), text = msg.Str("text");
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
        bool moved = editor.Edit(current.Key, kind, text, count, msg.Flag("select"));
        if (moved && current.Snapshot == null && kind is "left" or "right" or "up" or "down")
            send(new { type = "moved", id = ticket });
        Refresh(editor);
    }
}
