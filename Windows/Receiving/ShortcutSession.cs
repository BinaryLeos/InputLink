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

    internal void Subscribe(JsonElement ready, string activeLease)
    {
        lease = activeLease.Ticket() && ready.Str("type") == "ready" &&
            ready.Str("lease") == activeLease && ready.Flag("shortcuts") ? activeLease : "";
        ticket = "";
        sequence = 0;
        target = null;
        announced = composing = false;
    }

    internal void Refresh(bool inComposition)
    {
        if (lease == "" || !live()) return;
        var next = probe();
        if (!live()) return;
        composing = inComposition;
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
        // Drop requests left waiting behind a stalled editor or a file operation.
        bool Fresh() => Environment.TickCount64 - receivedAt is >= 0 and <= 1500;
        if (composing || fileBusy || !Fresh() ||
            Shortcut.Parse(message.Str("key"), message.Num("mods")) is not { } chord)
            return false;
        var expected = target;
        return dispatch(chord, () => live() && probe() == expected && Fresh() && live());
    }

    internal void Revoke()
    {
        if (lease != "" && ticket != "" && live())
            send(new { type = "keyTarget", lease, platform = "windows", id = "" });
        ticket = lease = "";
        target = null;
    }
}
