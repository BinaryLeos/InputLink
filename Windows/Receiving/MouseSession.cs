namespace InputLink;

// Only the receiver worker grants tickets or spends sequence numbers. The
// disconnect path and watchdog can also release a drag if UIA stops answering.
internal sealed class MouseSession(Func<MouseTarget?> probe, Func<MouseTarget, bool> current,
    Func<NativeEdit.Input, bool> allowed, Func<NativeEdit.Input, bool> dispatch,
    Func<object, bool> send, Func<bool> live, Func<long> now,
    Func<MousePosition?> readPosition, Func<MouseScreen, System.Drawing.Point, bool> position,
    Func<MouseScreen, nint, Func<bool>, bool, MouseWindow[]?>? readWindows = null,
    MouseIconCache? iconCache = null, Action<MousePosition?>? pointer = null) : IDisposable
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
    private bool map, renewMap;
    private MousePosition? reported;
    private MousePosition? marked;
    private long markedAt, correctionUntil;
    private bool windowsEnabled, iconsEnabled;
    private HashSet<string>? lastIcons;
    private int layoutGeneration;
    private long nextLayout;
    private MouseWindow[]? lastLayout;
    internal Task LayoutTask { get; private set; } = Task.CompletedTask;
    internal bool PositionPending { get; private set; }
    internal bool Active => announced && ticket != "";
    internal Action? DesktopInvalidated { get; set; }

    // An unresponsive focus probe must never leave a capture grant usable indefinitely.
    internal MouseScreen? DesktopScreen(string requestedLease, string requestedId)
    {
        lock (gate)
        {
            if (!map || interrupted || !Active || requestedLease != lease || requestedId != ticket ||
                !live() || now() > nextPoll + 500 || target is not { } expected || !current(expected))
                return null;
            return reported?.Screen;
        }
    }

    internal void Subscribe(JsonElement message, string activeLease)
    {
        Interrupt();
        lease = activeLease.Ticket() && message.Str("type") == "ready" &&
            message.Str("lease") == activeLease && message.Flag("mouse") ? activeLease : "";
        map = lease != "" && message.Flag("mouseMap");
        windowsEnabled = map && message.Flag("mouseWindows");
        iconsEnabled = windowsEnabled && iconCache != null && message.Flag("mouseIcons");
        renewMap = PositionPending = false;
        reported = null;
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
        if (lease == "" || !live())
        {
            lock (gate) Mark(null);
            return;
        }
        var next = editing ? null : probe();
        nextPoll = now() + 130;
        lock (gate)
        {
            if (next is { } focus && !current(focus)) next = null;
            if (!live()) { Mark(null); return; }
            if (!announced || interrupted || next != target)
            {
                Release();
                interrupted = false;
                Announce(next);
            }
            ReportPosition();
        }
    }

    private void Announce(MouseTarget? next)
    {
        Mark(null);
        ClearLayout();
        renewMap = PositionPending = false;
        reported = null;
        target = next;
        ticket = next == null ? "" : Fields.Token();
        sequence = 0;
        announced = send(new { type = "mouseTarget", lease, platform = "windows", id = ticket });
    }

    // SendInput may return before the system applies the last relative delta.
    // Take one extra sample after a short idle gap, without another UIA scan.
    internal void PollPosition()
    {
        lock (gate) ReportPosition(followUp: true);
    }

    // The callback only publishes the latest sample. The UI owns rendering and idle fade.
    private void Mark(MousePosition? value)
    {
        if (pointer == null || value == null && marked == null) return;
        marked = value;
        if (value != null) markedAt = now();
        try { pointer(value); }
        catch (Exception) { /* An optional display must not prevent a button release. */ }
    }

    private void ReportPosition(bool moved = false, bool followUp = false)
    {
        bool pending = PositionPending;
        PositionPending = false;
        if (!map || !Active || interrupted || target is not { } expected || !live() || !current(expected))
        {
            Mark(null);
            return;
        }
        var sample = readPosition();
        if (!live() || !current(expected)) { Mark(null); return; }
        // A queued absolute jump belongs to the screen previously advertised
        // with this ticket. Defer ticket rotation while dragging across screens.
        bool clearWindows = false;
        if (reported is { } old && old.Screen != sample?.Screen)
        {
            renewMap = true;
            // Same-size displays share a ticket during a drag. The phone
            // cannot infer that the previous outlines are no longer valid.
            clearWindows = (left || right) && lastLayout is { Length: > 0 } &&
                old.Screen.Width == sample?.Screen.Width && old.Screen.Height == sample?.Screen.Height;
            ClearLayout();
        }
        if (renewMap && !left && !right)
        {
            Announce(expected);
            moved = false;
        }
        if (!Active || sample is not { } value) { Mark(null); return; }
        bool changed = sample != reported;
        if (changed)
        {
            if (!send(new { type = "mousePosition", lease, id = ticket, width = value.Screen.Width,
                height = value.Screen.Height, x = value.X, y = value.Y })) { Mark(null); return; }
            reported = value;
        }
        if (moved)
        {
            // At a clipped edge a successful gesture can leave the position unchanged.
            // A burst may also read back the previous delta before the final one lands.
            Mark(value);
            correctionUntil = !changed || pending ? markedAt + 64 : long.MinValue;
        }
        else if (marked != null && marked != value)
        {
            // Only the existing 16 ms post-move readback can finish a phone gesture.
            // Later physical or RDP movement must clear the marker, never wake it.
            if (followUp && pending && now() <= correctionUntil) Mark(value);
            else Mark(null);
        }
        if (clearWindows) SendLayout(value.Screen, []);
        if (windowsEnabled) RequestLayout(expected, value.Screen);
    }

    private void ClearLayout()
    {
        Interlocked.Increment(ref layoutGeneration);
        DesktopInvalidated?.Invoke();
        nextLayout = 0;
        lastLayout = null;
        lastIcons = null;
        iconCache?.Clear();
    }

    private void SendLayout(MouseScreen screen, MouseWindow[] windows, Dictionary<string, byte[]>? images = null)
    {
        // The peer retains exactly the icons named by its previous layout.
        // JSON encodes each byte[] as one standard padded base64 string.
        var icons = images?.Where(pair => lastIcons?.Contains(pair.Key) != true)
            .Select(pair => pair.Value).ToArray();
        const string type = "mouseWindows";
        int width = screen.Width, height = screen.Height;
        if (icons is { Length: > 0 } ? send(new { type, lease, id = ticket, width, height, windows, icons })
            : send(new { type, lease, id = ticket, width, height, windows }))
        {
            lastLayout = windows;
            lastIcons = images?.Keys.ToHashSet();
        }
    }

    // At most one independent scan. Never wait for DWM on the input worker
    // or hold the button lock across desktop enumeration.
    private void RequestLayout(MouseTarget expected, MouseScreen screen)
    {
        if (readWindows == null || !LayoutTask.IsCompleted || now() < nextLayout) return;
        long started = now();
        nextLayout = started + (left || right ? 50 : 130);
        int generation = layoutGeneration;
        bool includeIcons = iconsEnabled;
        bool Current() => Volatile.Read(ref layoutGeneration) == generation && live();
        bool Live() => Current() && now() - started is >= 0 and <= 500;
        bool IconTarget() => Current() && current(expected) && readPosition()?.Screen == screen;
        LayoutTask = Task.Run(() =>
        {
            try
            {
                if (!Live() || !current(expected)) return;
                var windows = readWindows(screen, expected.Window, Live, includeIcons);
                if (windows == null || windows.Length > 128) return;
                lock (gate)
                {
                    if (!Live() || interrupted || !Active || !current(expected) || reported?.Screen != screen) return;
                    var images = includeIcons ? iconCache!.Decorate(screen, windows, IconTarget) : null;
                    if (lastLayout != null && windows.SequenceEqual(lastLayout, MouseWindow.DrawingComparer)) return;
                    SendLayout(screen, windows, images);
                }
            }
            catch (Exception) { /* Optional geometry may be unavailable. Retry on the next poll. */ }
        });
    }

    private bool Position(JsonElement message)
    {
        if (!map || left || right || reported is not { } last ||
            last.Screen.PointAt(message.Num("x"), message.Num("y")) is not { } point) return false;
        bool moved = position(last.Screen, point);
        // Read back even after a failure. Windows can clip the requested
        // point, or the display may have changed between validation and move.
        ReportPosition(moved);
        return moved;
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
        NativeEdit.Input input = default;
        if (kind == "position")
        {
            if (!map || message.EnumerateObject().Count() != 7) return false;
        }
        else
        {
            if (Parse(message, kind) is not { } parsed || parsed.MouseFlags != 0 && !allowed(parsed)) return false;
            input = parsed;
        }
        lock (gate)
        {
            long time = now();
            if (interrupted || !current(expected) || !live() || time - receivedAt is < 0 or > 500 ||
                (left || right) && time >= deadline)
            {
                Interrupt();
                return false;
            }
            if (kind == "position") return Position(message);
            if (kind == "release")
            {
                Mark(null);
                Release();
                if (renewMap) ReportPosition();
                return true;
            }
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
            if (map && kind == "move")
            {
                ReportPosition(moved: true);
                PositionPending = true;
            }
            else if (renewMap && !left && !right) ReportPosition();
            else if (kind == "hold" && marked is { } point && time - markedAt < HoldTimeout) Mark(point);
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
            PositionPending = false;
            Mark(null);
            ClearLayout();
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
