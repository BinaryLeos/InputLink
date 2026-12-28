using System.Drawing;
using System.Text.Json;
using InputLink;

// Synthetic monitors only. Neither query nor change the local cursor.
internal static class MousePositionChecks
{
    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }

    internal static void Run()
    {
        var first = new MouseScreen(1, -5120, -640, 5120, 2160);
        var second = new MouseScreen(2, 0, 0, 5120, 2160);
        Check(MousePosition.FromDesktop(1, -5120, -640, 0, 1520, new(-5120, -640)) == new MousePosition(first, 0, 0)
            && first.PointAt(5119, 2159) == new Point(-1, 1519) && first.PointAt(5120, 0) == null
            && MousePosition.FromDesktop(1, -5120, -640, 0, 1520, new(0, 600)) == null,
            "Negative origin, full monitor and exclusive right edge");
        Check(MousePosition.FromDesktop(1, 0, 0, 2, 131072, new(1, 131071)) is { X: 1, Y: 131071 } &&
            MousePosition.FromDesktop(1, 0, 0, 1, 2, new()) == null &&
            MousePosition.FromDesktop(0, 0, 0, 2, 2, new()) == null &&
            MousePosition.FromDesktop(1, 0, 0, 2, 131073, new()) == null &&
            MousePosition.FromDesktop(1, int.MinValue, 0, int.MaxValue, 1024, new()) == null,
            "Monitor bounds and integer overflow");
        foreach (int held in new[] { 1, 2, 4, 5, 6 })
            Check(!NativeEdit.ButtonsFree(k => k == held), "Physical mouse button blocks positioning");

        const string lease = "test";
        var target = new MouseTarget(17, 23, 0);
        MousePosition? cursor = new(first, 240, 520);
        var notices = new List<JsonElement>();
        var events = new List<uint>();
        var jumps = new List<Point>();
        bool live = true, delay = false;
        int sequence = 0, samples = 0;
        string ticket = "";
        static JsonElement Json(object value) => JsonSerializer.SerializeToElement(value);
        using var session = new MouseSession(() => target, key => key == target, _ => true, input =>
        {
            events.Add(input.MouseFlags);
            if (input.MouseFlags == NativeEdit.Move && !delay && cursor is { } before)
                cursor = before with { X = before.X + input.MouseX, Y = before.Y + input.MouseY };
            return true;
        }, msg => { notices.Add(Json(msg)); return true; }, () => live, () => 1000,
        () => { samples++; return cursor; }, (screen, requested) =>
        {
            if (screen != cursor?.Screen) return false;
            jumps.Add(requested);
            // Simulate ClipCursor constraining the right edge.
            cursor = new(screen, Math.Min(screen.Width - 2, requested.X - screen.Left), requested.Y - screen.Top);
            return true;
        });
        void Ticket()
        {
            var grant = notices[^2];
            Check(grant.Str("type") == "mouseTarget" && grant.Str("id").Ticket() &&
                grant.Str("id") != ticket && grant.Str("lease") == lease, "Renewed mouse ticket before map");
            ticket = grant.Str("id");
            sequence = 0;
        }
        void Position()
        {
            var msg = notices[^1];
            Check(msg.Str("type") == "mousePosition" && msg.Str("id") == ticket && msg.Str("lease") == lease &&
                cursor is { } actual && msg.Num("width") == actual.Screen.Width && msg.Num("height") == actual.Screen.Height &&
                msg.Num("x") == actual.X && msg.Num("y") == actual.Y && msg.EnumerateObject().Count() == 7,
                "Send only negotiated fields for the real cursor");
        }
        bool Try(string kind, int x = 0, int y = 0) =>
            session.Receive(Json(new { type = "mouse", lease, id = ticket, seq = ++sequence, kind, x, y }), 1000);
        session.Subscribe(Json(new { type = "ready", lease, mouseMap = true }), lease);
        session.Refresh(false);
        Check(!session.Active && samples == 0, "Map capability alone cannot enable the mouse");
        session.Subscribe(Json(new { type = "ready", lease, mouse = true, mouseMap = true }), lease);
        session.Refresh(true);
        Check(samples == 0, "No sampling while editing");
        session.Refresh(false);
        Ticket();
        Position();
        session.Refresh(false);
        Check(notices.Count == 3 && !session.NeedsRefresh(Json(new { type = "mouse", lease, id = ticket,
            seq = 1, kind = "position", x = 1, y = 1 })) && Try("move", -11, 4),
            "Deduplicate identical samples and avoid UIA scans on each absolute move");
        Position();
        delay = true;
        Check(Try("move", 5) && session.PositionPending && notices.Count == 4, "Pending asynchronous motion");
        cursor = new(first, 234, 524);
        session.PollPosition();
        Position();
        Check(!session.PositionPending && notices.Count == 5, "One delayed readback");
        cursor = new(first, 502, 1000);
        session.Refresh(false);
        Position();
        Check(!Try("position", -1, 1) && !Try("position", 1, 2160) && !Try("position", 5120, 1) &&
            !session.Receive(Json(new { type = "mouse", lease, id = ticket, seq = ++sequence,
                kind = "position", x = 1.5, y = 2 }), 1000) &&
            !session.Receive(Json(new { type = "mouse", lease, id = ticket, seq = ++sequence,
                kind = "position", x = 1, y = 2, click = true }), 1000) && jumps.Count == 0,
            "No clipping invalid coordinates, extra fields or implicit clicks");
        Check(Try("position", 5119, 2159) && jumps.Single() == new Point(-1, 1519) &&
            cursor?.X == 5118 && events.SequenceEqual([1u, 1u]), "Jump beyond 4096 has no button events");
        Position();
        Check(Try("leftDown") && !Try("position", 1, 1), "No jumping during a drag");
        cursor = new(second, 23, 741);
        session.Refresh(false);
        Position();
        Check(Try("move", 1, 1) && Try("hold") && Try("leftUp") && events.SequenceEqual([1u, 1u, 2u, 1u, 4u]),
            "Cross-monitor drag keeps ticket until release");
        Ticket();
        Position();
        cursor = new(first, 3, 4);
        Check(!Try("position", 17, 23) && jumps.Count == 1, "Same resolution but different monitor before jump");
        Ticket();
        Position();
        var resized = first with { Width = 2048 };
        cursor = new(resized, 5, 7);
        session.Refresh(false);
        Check(!Try("position", 0, 0), "Old resolution cannot place the cursor");
        Ticket();
        Position();
        cursor = null;
        session.Refresh(false);
        Check(notices[^1].Str("type") == "mouseTarget" && !Try("position"), "Lost monitor revokes old coordinates");
        cursor = new(resized, 0, 0);
        session.Refresh(false);
        Ticket();
        Position();
        Check(Try("position", 0, 0) && jumps.Count == 2, "Recovered map accepts top-left corner");
        live = false;
        int beforePause = samples;
        session.Refresh(false);
        session.PollPosition();
        Check(!Try("position") && beforePause == samples, "Idle or disconnect stops sampling and repositioning");
        Console.WriteLine("Mouse map negotiation, clipping, display changes and cross-monitor drag OK");
    }
}
