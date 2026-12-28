namespace InputLink;

internal sealed partial class Preferences
{
    public static string Home => AppContext.BaseDirectory;
    public bool Mirror { get; set; } = true;
    public bool Reconnect { get; set; } = true;
    public bool Receiving { get; set; }
    public bool ReceivePaused { get; set; }
    public bool Paused { get; set; }
    public bool ImportLegacy { get; set; }
    [System.Text.Json.Serialization.JsonIgnore]
    public string Last { get; set; } = "";
    public int Port { get; set; }
    public int Size { get; set; } = 19;
    // Older portable profiles and the original release template omit this setting.
    public const int DefaultLineSpacing = 100;
    public int LineSpacingPercent { get; set; } = DefaultLineSpacing;
    // The receiver worker reads a complete snapshot while the settings dialog updates it.
    private readonly Lock pointerGate = new();
    private PointerSettings pointer = PointerSettings.Default;
    public PointerSettings Pointer
    {
        get { lock (pointerGate) return pointer; }
        set { lock (pointerGate) pointer = value.Normalized(); }
    }
    // Preserve the two persisted permissions when upgrading. Only an explicit
    // change to the single switch grants both manual receipt and paste.
    public bool ReceiveFiles { get; set; } = true;
    public bool ChatAttachments { get; set; } = true;
    [System.Text.Json.Serialization.JsonIgnore]
    public bool Attachments
    {
        get => ReceiveFiles || ChatAttachments;
        set => ReceiveFiles = ChatAttachments = value;
    }
    [System.Text.Json.Serialization.JsonIgnore]
    public List<Peer> Trusted { get; set; } = [];
    public void RememberRole(bool receiving, bool pause)
    {
        if (Receiving == receiving && (!receiving || ReceivePaused == pause)) return;
        Receiving = receiving;
        if (receiving) ReceivePaused = pause;
        Save();
    }

    public static bool ValidId(string? id) => id is { Length: 64 } && id.All(c => char.IsAsciiHexDigitLower(c));
    public void Remember(Peer p, bool receiving)
    {
        var previous = Trusted.Find(x => x.Id == p.Id);
        if (receiving) p = p with { Host = previous?.Host ?? "", Port = previous?.Port ?? 0 };
        else { Last = p.Id; Paused = false; }
        Trusted.RemoveAll(x => x.Id == p.Id);
        Trusted.Insert(0, p);
        Save();
    }
}

internal static class Fields
{
    public static string Str(this JsonElement el, string name) =>
        el.ValueKind == JsonValueKind.Object && el.TryGetProperty(name, out var n) && n.ValueKind == JsonValueKind.String
            ? n.GetString()! : "";
    public static bool Flag(this JsonElement el, string name) =>
        el.TryGetProperty(name, out var n) && n.ValueKind == JsonValueKind.True;
    public static int Num(this JsonElement el, string name, int fallback = -1) =>
        el.TryGetProperty(name, out var n) && n.ValueKind == JsonValueKind.Number && n.TryGetInt32(out int value) ? value : fallback;
    public static string Token() => Guid.NewGuid().ToString("N");
    public static bool Ticket(this string? id) => id?.Length is > 0 and <= 64;

    public const int MaxBytes = 256 * 1024;
    private static readonly UTF8Encoding Strict = new(false, true);
    public static bool Fits(this string text)
    {
        if (text.Length > MaxBytes || text.Contains('\0')) return false;
        try { return Strict.GetByteCount(text) <= MaxBytes; }
        catch (EncoderFallbackException) { return false; }
    }
    private static bool Boundary(string s, int i) =>
        i >= 0 && i <= s.Length && (i == s.Length || !char.IsLowSurrogate(s[i]));
    public static bool Valid(this TextSnapshot s) =>
        s.Text.Fits() && Boundary(s.Text, s.Anchor) && Boundary(s.Text, s.Head);

    // Prefer the selected span over a longest-prefix diff for repeated characters.
    public static (int Start, int End, string Text) Delta(TextSnapshot before, TextSnapshot after)
    {
        string a = before.Text, b = after.Text;
        if (a == b) return (0, 0, "");
        int start = Math.Min(before.Anchor, before.Head), end = Math.Max(before.Anchor, before.Head);
        int until = end + b.Length - a.Length;
        if (until >= start && a.AsSpan(0, start).SequenceEqual(b.AsSpan(0, start))
            && a.AsSpan(end).SequenceEqual(b.AsSpan(until))) return (start, end, b[start..until]);
        start = 0;
        while (start < Math.Min(a.Length, b.Length) && a[start] == b[start]) start++;
        if (!Boundary(a, start)) start--;
        end = a.Length;
        until = b.Length;
        while (end > start && until > start && a[end - 1] == b[until - 1]) { end--; until--; }
        if (!Boundary(a, end)) { end++; until++; }
        return (start, end, b[start..until]);
    }

    public static TextSnapshot? Patched(this TextSnapshot before, JsonElement msg)
    {
        int a = msg.Num("start"), b = msg.Num("end");
        if (a > b || !Boundary(before.Text, a) || !Boundary(before.Text, b)
            || !msg.TryGetProperty("text", out var t) || t.ValueKind != JsonValueKind.String) return null;
        var text = t.GetString()!;
        if (!text.Fits()) return null;
        string result = string.Concat(before.Text.AsSpan(0, a), text, before.Text.AsSpan(b));
        int cs = msg.Num("cs"), ce = msg.Num("ce");
        if ((cs != -1 || ce != -1) && (cs >= ce || !Boundary(result, cs) || !Boundary(result, ce))) return null;
        var snapshot = new TextSnapshot(result, msg.Num("anchor"), msg.Num("head"));
        return snapshot.Valid() ? snapshot : null;
    }
}
