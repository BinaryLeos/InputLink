using System.Text.Json;
using InputLink;

// All positions, input events and clock ticks are synthetic.
internal static class PointerSessionChecks
{
    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }

    internal static void Run()
    {
        const string lease = "pointer";
        var first = new MouseScreen(11, -800, 0, 800, 600);
        var second = first with { Handle = 12, Left = 0 };
        var focus = new MouseTarget(7, 42, 1);
        MousePosition? cursor = new(first, 5, 7);
        var marks = new List<MousePosition?>();
        var buttons = new List<uint>();
        string id = "";
        int sequence = 0, reads = 0;
        long now = 4000;
        bool live = true, delayed = false, accepted = true;
        static JsonElement Json(object value) => JsonSerializer.SerializeToElement(value);
        using var session = new MouseSession(() => focus, key => key == focus, _ => true, input =>
        {
            if (!accepted) return false;
            if (input.MouseFlags != NativeEdit.Move) buttons.Add(input.MouseFlags);
            else if (!delayed && cursor is { } old) cursor = old with { X = old.X + input.MouseX * 2 };
            return true;
        }, message =>
        {
            var frame = Json(message);
            if (frame.Str("type") == "mouseTarget")
            {
                id = frame.Str("id");
                sequence = 0;
            }
            return true;
        }, () => live, () => now, () => { reads++; return cursor; }, (screen, point) =>
        {
            if (!accepted || cursor?.Screen != screen) return false;
            cursor = new(screen, Math.Min(screen.Width - 2, point.X - screen.Left), point.Y - screen.Top);
            return true;
        }, pointer: marks.Add);

        void Start(bool map = true)
        {
            session.Subscribe(Json(new { type = "ready", lease, mouse = true, mouseMap = map }), lease);
            session.Refresh(false);
        }
        bool Send(string kind, int x = 0, int y = 0, long age = 0) =>
            session.Receive(Json(new { type = "mouse", lease, id, seq = ++sequence, kind, x, y }), now - age);
        void Expect(MousePosition?[] expected, string reason)
        {
            Check(marks.SequenceEqual(expected), reason);
            marks.Clear();
        }

        Start(false);
        Check(Send("move", 1) && reads == 0, "Legacy sender never enables position sampling");
        Start();
        cursor = new(first, 400, 50);
        session.Refresh(false);
        Check(Send("leftDown") && Send("hold") && Send("leftUp") && Send("wheel", 0, 1), "No-motion inputs");
        accepted = false;
        Check(!Send("move", 2) && !Send("position", 20, 1), "Rejected moves");
        accepted = true;
        Check(!Send("position", 800, 0), "Outside monitor");
        Expect([], "No marker on subscription, physical motion, buttons or failed input");

        Check(Send("move", 9), "Relative motion");
        session.PollPosition();
        Expect([new(first, 418, 50)], "Use the native readback including pointer acceleration");
        Check(Send("position", 799, 200), "Absolute jump");
        now += 3000;
        session.Refresh(false);
        Check(Send("position", 799, 200), "Repeat at the clipped edge after idle fade");
        Expect([new(first, 798, 200), new(first, 798, 200)], "Identical phone positions refresh the timer");
        cursor = new(first, 100, 20);
        session.Refresh(false);
        cursor = new(first, 120, 20);
        session.Refresh(false);
        Expect([null], "A physical mouse clears the marker once and cannot wake it");

        delayed = true;
        var before = cursor;
        Check(Send("move", 5), "Pending movement");
        now += 16;
        cursor = new(first, 130, 20);
        session.PollPosition();
        Expect([before, cursor], "The delayed readback finishes the same phone gesture");
        Check(Send("move", 5), "Pending motion before a delayed poll");
        before = cursor;
        now += 130;
        cursor = new(first, 200, 20);
        session.PollPosition();
        Expect([before, null], "A late poll cannot attribute unrelated input to the phone");
        Check(Send("move", 5) && Send("release") && Send("release"), "Cancel pending motion");
        before = cursor;
        cursor = new(first, 210, 20);
        session.PollPosition();
        Expect([before, null], "Cancelled motion does not come back at the next poll");
        Check(Send("leftDown") && Send("move", 5), "Delayed movement while pressed");
        before = cursor;
        now += 400;
        Check(Send("hold"), "Hold after the readback interval");
        cursor = new(first, 100, 90);
        session.PollPosition();
        now += 400;
        Check(Send("hold") && Send("leftUp"), "Hold after local mouse takeover");
        Expect([before, before, null], "Hold cannot prolong the correction interval or revive a hidden marker");

        delayed = false;
        Check(Send("leftDown") && Send("move", 3), "Drag");
        Expect([cursor], "Drag marker");
        int samples = reads;
        for (int i = 0; i < 8; i++)
        {
            now += 400;
            Check(Send("hold"), "Renew a stationary drag");
            Expect([cursor], "Keep drag visible past the idle fade");
        }
        Check(reads == samples, "Hold does not resample the desktop");
        string drag = id;
        cursor = new(second, 0, 30);
        Check(Send("move", 3) && id == drag && Send("leftUp") && id != drag, "Cross-screen drag");
        Expect([cursor, null], "Retain the marker during the drag and drop it on ticket rotation");

        Check(Send("move", 1), "Phone movement before focus change");
        focus = focus with { Window = 8 };
        session.Refresh(false);
        Expect([cursor, null], "Window changes revoke the previous marker");
        Check(Send("move", 1), "Phone movement before editing");
        session.Refresh(true);
        session.PollPosition();
        session.Refresh(false);
        Expect([cursor, null], "Entering an editor clears even pending motion");
        Check(Send("move", 1), "Phone movement before monitor loss");
        before = cursor;
        cursor = null;
        session.Refresh(false);
        cursor = new(first, 15, 20);
        session.Refresh(false);
        Expect([before, null], "Restoring monitor coordinates cannot replay a marker");

        Check(Send("rightDown") && Send("move", 1), "Watchdog drag");
        now += 1600;
        session.Expire();
        Check(buttons[^1] == NativeEdit.RightUp, "Expiry releases pressed buttons");
        session.Refresh(false);
        Expect([cursor, null], "Watchdog interrupts the marker");
        Check(Send("move", 1) && !Send("move", 1, age: 501), "Expired message");
        session.Refresh(false);
        Expect([cursor, null], "Stale input interrupts the marker");
        Check(Send("move", 1), "Phone movement before idle");
        session.Subscribe(Json(new { type = "idle" }), "");
        Start();
        Expect([cursor, null], "Resubscription does not revive a cancelled marker");
        Check(Send("move", 1), "Phone movement before disconnect");
        live = false;
        session.Refresh(false);
        session.Interrupt();
        Expect([cursor, null], "Disconnect and interrupt clear only once");
        Console.WriteLine("Phone pointer readback, delayed moves, local input, drag and revocation OK");
    }
}
