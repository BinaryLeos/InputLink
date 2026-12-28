namespace InputLink;

// UI thread only. A lease belongs to one uninterrupted foreground interval.
internal sealed class InputSession(Func<object, bool> send)
{
    private string lease = "", epoch = "";
    private int seq, revision;
    private bool share;
    public string Ticket { get; private set; } = "";
    public string Kind { get; private set; } = "";
    public string Action { get; private set; } = "";
    public bool Multiline { get; private set; }
    public bool Secret => Kind is "password" or "pin";
    public bool SecretKeys { get; private set; }
    public bool Ready => lease.Length > 0 && Ticket.Length > 0;
    public string FileKey { get; private set; } = "";
    public bool Relay { get; private set; }
    public string[]? Accept { get; private set; }
    public TextSnapshot? Snapshot { get; private set; }
    public event Action? Changed;

    public void Resume(bool mirror)
    {
        if (lease != "") return;
        share = mirror;
        lease = Fields.Token();
        if (!send(new { type = "ready", lease, mirror, relay = true, secretKeys = true })) Pause(false);
    }
    public void Pause(bool notify = true)
    {
        if (notify && lease != "") send(new { type = "idle" });
        lease = Ticket = FileKey = Kind = Action = epoch = "";
        SecretKeys = false;
        Snapshot = null;
        seq = revision = 0;
        Changed?.Invoke();
    }
    public void Receive(JsonElement msg)
    {
        if (lease == "") return;
        string type = msg.Str("type"), id = msg.Str("id");
        if (type == "moved" && id == Ticket && Snapshot == null) { Changed?.Invoke(); return; }
        if (msg.Str("lease") != lease) return;
        if (type == "target")
        {
            if (id != Ticket) seq = 0;
            Ticket = id.Ticket() ? id : "";
            Kind = msg.Str("kind");
            SecretKeys = Ready && Secret && msg.Flag("secretKeys");
            Action = msg.Str("action");
            Multiline = msg.Flag("multiline");
            FileKey = !Secret && msg.Str("fileKey").Ticket() ? msg.Str("fileKey") : "";
            Relay = msg.Flag("relay") && Kind == "text";
            Accept = msg.Flag("tryFiles") ? null :
                msg.TryGetProperty("accept", out var arr) && arr.ValueKind == JsonValueKind.Array
                    ? arr.EnumerateArray().Take(64).Select(x => x.GetString() ?? "").ToArray() : [];
        }
        else if (type != "state" || !Ready || id != Ticket) return;
        Snapshot = null;
        if (Ready && share && !Secret && msg.TryGetProperty("mirror", out var m) && m.ValueKind == JsonValueKind.Object
            && m.Str("epoch").Ticket() && m.TryGetProperty("text", out var text) && text.ValueKind == JsonValueKind.String)
        {
            var value = new TextSnapshot(text.GetString()!, m.Num("anchor"), m.Num("head"));
            if (value.Valid() && m.Num("revision", 0) >= 0)
            {
                Snapshot = value;
                epoch = m.Str("epoch");
                revision = m.Num("revision", 0);
            }
        }
        Changed?.Invoke();
    }

    public bool Change(TextSnapshot after)
    {
        if (!Ready || Snapshot is not { } before || !after.Valid()) return false;
        if (before == after) return true;
        var (start, end, text) = Fields.Delta(before, after);
        if (!send(new { type = "patch", id = Ticket, seq = ++seq, epoch, revision,
            start, end, text, anchor = after.Anchor, head = after.Head, cs = -1, ce = -1 })) return false;
        Snapshot = after;
        revision++;
        return true;
    }

    public bool Edit(string kind, string text = "", int count = 1, bool select = false)
    {
        if (!Ready || !text.Fits() || count is < 1 or > 256) return false;
        if (kind is "enter" or "escape" && (!SecretKeys || text.Length != 0 || count != 1 || select))
            return false;
        return send(new { type = "edit", id = Ticket, seq = ++seq, kind, text, count, select });
    }
}
