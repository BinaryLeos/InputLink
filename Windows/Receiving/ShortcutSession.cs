namespace InputLink;

// Owned by the receiving worker. Never creates an editing, file or mirror ticket.
internal sealed class ShortcutSession(
    Func<ShortcutFocus?> probe, Func<Shortcut, Func<bool>, bool> dispatch,
    Func<object, bool> send, Func<bool> live)
{
    private string lease = "", ticket = "";
    private int sequence;
    private ShortcutFocus? target;
    private bool announced;
    private bool composing;
    internal bool SecretKeys { get; private set; }

    internal void Subscribe(JsonElement ready, string activeLease)
    {
        bool active = activeLease.Ticket() && ready.Str("type") == "ready" && ready.Str("lease") == activeLease;
        lease = active && ready.Flag("shortcuts") ? activeLease : "";
        SecretKeys = active && ready.Flag("secretKeys");
        ticket = "";
        sequence = 0;
        target = null;
        announced = composing = false;
    }

    internal void Refresh(bool inComposition, bool secret = false)
    {
        composing = inComposition;
        if (lease == "" || !live()) return;
        var next = secret ? null : probe();
        if (!live()) return;
        if (announced && next == target) return;
        target = next;
        sequence = 0;
        ticket = next == null ? "" : Fields.Token();
        announced = send(new { type = "keyTarget", lease, platform = "windows", id = ticket });
    }

    internal bool Receive(JsonElement message, long receivedAt, bool fileBusy = false)
    {
        if (lease == "" || !announced || target == null || !live() ||
            message.Str("type") != "shortcut" || message.Str("lease") != lease ||
            message.Str("id") != ticket || sequence == int.MaxValue || message.Num("seq") != sequence + 1)
            return false;
        sequence++; // A rejected or interrupted attempt is also spent.
        return Shortcut.Parse(message.Str("key"), message.Num("mods")) is { } chord &&
            Dispatch(chord, receivedAt, fileBusy);
    }

    private bool Dispatch(Shortcut chord, long receivedAt, bool fileBusy, Func<bool>? checkEditor = null)
    {
        if (target == null) return false;
        var expected = target;
        return Send(chord, receivedAt, fileBusy, () => (checkEditor == null || checkEditor()) && probe() == expected);
    }

    private bool Send(Shortcut chord, long receivedAt, bool fileBusy, Func<bool> focused)
    {
        // Drop requests left waiting behind a stalled editor or a file operation.
        bool Fresh() => Environment.TickCount64 - receivedAt is >= 0 and <= 1500;
        return !composing && !fileBusy && Fresh() && live() &&
            dispatch(chord, () => live() && focused() && Fresh() && live());
    }

    internal bool OffersSecret(TargetInfo field) => SecretKeys && target == null &&
        field is { Secret: true, SecretGeneration: not null, Snapshot: null, Multiline: false,
            Chat: false, Mixed: false, ShiftEnter: false };

    // Uses the already checked edit ticket and edit sequence, never a keyTarget.
    // Require exactly the seven regular edit fields. No modifiers, extra payload,
    // duplicate fields, fallback text, or arbitrary keys may enter this path.
    internal bool SecretEdit(JsonElement message, long receivedAt, bool fileBusy, TargetInfo field,
        Func<TargetInfo?> read)
    {
        if (!OffersSecret(field) || message.Str("type") != "edit" || !message.Str("id").Ticket() ||
            message.Num("seq") < 1 || message.Num("count") != 1 ||
            !message.TryGetProperty("text", out var text) || text.ValueKind != JsonValueKind.String ||
            !text.ValueEquals("") || !message.TryGetProperty("select", out var select) ||
            select.ValueKind != JsonValueKind.False || message.EnumerateObject().Count() != 7) return false;
        var key = message.Str("kind") switch
        {
            "enter" => Shortcut.Parse("Enter", 0),
            "escape" => Shortcut.Parse("Esc", 0),
            _ => null
        };
        return key != null && Send(key, receivedAt, fileBusy, () => read() == field);
    }

    internal bool OffersLine(TargetInfo field) =>
        lease != "" && field is { Kind: "text", Multiline: true, ShiftEnter: true };

    // The edit/patch receiver has already consumed its own sequence and
    // checked the text ticket, epoch and revision. The extra ticket binds
    // this explicit line break to the current keyboard focus as well.
    internal bool LineBreak(JsonElement message, long receivedAt, bool fileBusy, TargetInfo field,
        TextSnapshot? after, Func<TargetInfo?> read, Func<TextSnapshot, Func<bool>, bool> confirm)
    {
        if (!OffersLine(field) || !announced || ticket == "" || message.Str("lineKey") != ticket ||
            message.Str("text") != "\n") return false;
        if (field.Snapshot is { } before)
        {
            int start = Math.Min(before.Anchor, before.Head), end = Math.Max(before.Anchor, before.Head);
            if (message.Str("type") != "patch" || message.Num("start") != start || message.Num("end") != end ||
                message.Num("cs", -2) != -1 || message.Num("ce", -2) != -1 || after == null ||
                after.Anchor != start + 1 || after.Head != start + 1 ||
                after.Text.Length != before.Text.Length - (end - start) + 1 || after.Text[start] != '\n' ||
                !after.Text.AsSpan(0, start).SequenceEqual(before.Text.AsSpan(0, start)) ||
                !after.Text.AsSpan(start + 1).SequenceEqual(before.Text.AsSpan(end))) return false;
        }
        else if (field.Mixed || after != null || message.Str("type") != "edit" ||
            message.Str("kind") != "commit" || message.Num("count") != 1 ||
            !message.TryGetProperty("select", out var select) || select.ValueKind != JsonValueKind.False) return false;

        bool SameEditor() => probe() == target && live() && read() is { } now &&
            now.Key == field.Key && OffersLine(now) && (!field.Mixed || now.Mixed) &&
            now.Snapshot == field.Snapshot;
        return Dispatch(Shortcut.Parse("Enter", 4)!, receivedAt, fileBusy, SameEditor) &&
            (after == null || live() && confirm(after, live));
    }

    internal void Revoke()
    {
        if (lease != "" && ticket != "" && live())
            send(new { type = "keyTarget", lease, platform = "windows", id = "" });
        ticket = lease = "";
        SecretKeys = false;
        target = null;
    }
}
