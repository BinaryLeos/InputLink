namespace InputLink;

// Only the receiver worker grants tickets or spends sequence numbers. The
// disconnect path and watchdog can also release a drag if UIA stops answering.
internal sealed class MouseSession(Func<MouseTarget?> probe, Func<MouseTarget, bool> current,
    Func<NativeEdit.Input, bool> allowed, Func<NativeEdit.Input, bool> dispatch,
    Func<object, bool> send, Func<bool> live, Func<long> now) : IDisposable
{
    private const int HoldTimeout = 1600;
    private readonly object gate = new();
    private Timer? watchdog;
    private long deadline, nextPoll;
    private bool left, right, interrupted;
    private MouseTarget? target;
    private string lease = "", ticket = "";
    private int sequence;
    private bool announced;
    internal bool Active => announced && ticket != "";

    internal void Subscribe(JsonElement message, string activeLease)
    {
        Interrupt();
        lease = activeLease.Ticket() && message.Str("type") == "ready" &&
            message.Str("lease") == activeLease && message.Flag("mouse") ? activeLease : "";
        target = null;
        ticket = "";
        announced = false;
    }

    private bool Matches(JsonElement message) => Active && live() && message.Str("type") == "mouse" &&
        message.Str("lease") == lease && message.Str("id") == ticket && sequence != int.MaxValue &&
        message.Num("seq") == sequence + 1;

    // Continuous motion must not starve the normal focus poll. A new click
    // also rechecks for an editor in the same HWND before pressing a button.
    internal bool NeedsRefresh(JsonElement message) => Active && live() &&
        (now() >= nextPoll || message.Str("kind") is "leftDown" or "rightDown" && Matches(message));

    internal void Refresh(bool editing)
    {
        if (lease == "" || !live()) return;
        var next = editing ? null : probe();
        nextPoll = now() + 130;
        lock (gate)
        {
            if (next is { } focus && !current(focus)) next = null;
            if (!live() || announced && !interrupted && next == target) return;
            Release();
            interrupted = false;
        }
        target = next;
        ticket = next == null ? "" : Fields.Token();
        sequence = 0;
        announced = send(new { type = "mouseTarget", lease, platform = "windows", id = ticket });
    }

    private static NativeEdit.Input? Parse(JsonElement message, string kind)
    {
        int x = message.Num("x", int.MinValue), y = message.Num("y", int.MinValue);
        if (message.EnumerateObject().Count() != 7 ||
            x is < -4096 or > 4096 || y is < -4096 or > 4096) return null;
        if (kind == "move" && (x != 0 || y != 0))
            return new() { MouseFlags = NativeEdit.Move, MouseX = x, MouseY = y };
        if (kind == "wheel" && x == 0 && y is >= -12 and <= 12 && y != 0)
            return new() { MouseFlags = NativeEdit.Wheel, MouseData = 120 * y };
        if (x != 0 || y != 0) return null;
        return kind switch
        {
            "leftDown" => new() { MouseFlags = NativeEdit.LeftDown },
            "rightDown" => new() { MouseFlags = NativeEdit.RightDown },
            "leftUp" => new() { MouseFlags = NativeEdit.LeftUp },
            "rightUp" => new() { MouseFlags = NativeEdit.RightUp },
            "hold" or "release" => new(),
            _ => null
        };
    }

    internal bool Receive(JsonElement message, long receivedAt)
    {
        if (target is not { } expected || !Matches(message)) return false;
        sequence++;
        string kind = message.Str("kind");
        // Keep potentially blocking checks outside the button lock.
        if (Parse(message, kind) is not { } input || input.MouseFlags != 0 && !allowed(input)) return false;
        lock (gate)
        {
            long time = now();
            if (interrupted || !current(expected) || !live() || time - receivedAt is < 0 or > 500 ||
                (left || right) && time >= deadline)
            {
                Interrupt();
                return false;
            }
            if (kind == "release") { Release(); return true; }
            if (kind == "hold" && !left && !right ||
                kind == "leftDown" && left || kind == "leftUp" && !left ||
                kind == "rightDown" && right || kind == "rightUp" && !right) return false;
            if (kind != "hold" && !dispatch(input))
            {
                if (left || right) Interrupt();
                return false;
            }
            if (kind is "leftDown" or "leftUp") left = kind == "leftDown";
            if (kind is "rightDown" or "rightUp") right = kind == "rightDown";
            if (kind is "hold" or "leftDown" or "rightDown")
            {
                deadline = time + HoldTimeout;
                watchdog ??= new Timer(_ => Expire());
                watchdog.Change(HoldTimeout, Timeout.Infinite);
            }
            return true;
        }
    }

    internal void Expire()
    {
        lock (gate)
        {
            if (!left && !right) return;
            long remaining = deadline - now();
            if (remaining <= 0) Interrupt();
            else watchdog?.Change((int)remaining, Timeout.Infinite);
        }
    }

    private void Release()
    {
        if (left) dispatch(new NativeEdit.Input { MouseFlags = NativeEdit.LeftUp });
        if (right) dispatch(new NativeEdit.Input { MouseFlags = NativeEdit.RightUp });
        left = right = false;
    }

    internal void Interrupt()
    {
        lock (gate)
        {
            interrupted = true;
            Release();
        }
    }

    public void Dispose()
    {
        Interrupt();
        watchdog?.Dispose();
        if (Active && live()) send(new { type = "mouseTarget", lease, platform = "windows", id = "" });
        ticket = lease = "";
    }
}
