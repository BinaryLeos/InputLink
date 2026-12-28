using System.Runtime.InteropServices;
using System.Text.Json;
using InputLink;

// No desktop, cursor, keyboard or editor access. Capture the exact INPUT
// records which the native adapter would otherwise pass to SendInput.
internal static class MouseChecks
{
    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }

    internal static void Run()
    {
        NativeEvents();
        Session();
        MousePositionChecks.Run();
        MouseWindowChecks.Run();
        MouseIconChecks.Run();
        TaskbarIconsChecks.Run();
        Console.WriteLine("Mouse negotiation, motion, drag, wheel, expiry, focus and interruption checks OK");
    }

    private static void NativeEvents()
    {
        static int Offset(string name) => (int)Marshal.OffsetOf<NativeEdit.Input>(name);
        Check(Marshal.SizeOf<NativeEdit.Input>() == 40 && Offset("MouseX") == 8 && Offset("MouseY") == 12 &&
            Offset("MouseData") == 16 && Offset("MouseFlags") == 20 && Offset("Flags") == 12,
            "Windows x64 mouse and keyboard INPUT union");
        static bool Allowed(uint flags, int held = 0, bool hit = true) =>
            NativeEdit.MouseAllowed(new NativeEdit.Input { MouseFlags = flags }, key => held == key, () => hit);
        foreach (uint flags in new uint[] { 2, 8, 0x800 })
        {
            Check(Allowed(flags) && !Allowed(flags, hit: false), "Reject protected or changed window under cursor");
            foreach (int key in new[] { 16, 17, 18, 91, 92 })
                Check(!Allowed(flags, key), "Local modifier blocks a new click or scrolling");
        }
        Check(!Allowed(2, 1) && !Allowed(8, 2) && Allowed(4, 1, false) && Allowed(16, 2, false) &&
            Allowed(1, hit: false) && !Allowed(0x1000), "Do not take over a local press or block cleanup");
    }

    private static void Session()
    {
        const string lease = "mouse-test";
        var first = new MouseTarget(10, 200, 0);
        MouseTarget? focus = first;
        var events = new List<NativeEdit.Input>();
        var notices = new List<JsonElement>();
        int probes = 0, sequence = 0;
        bool active = true, permitted = true, accepted = true;
        long now = 3000;
        string id = "";
        static JsonElement Json(object value) => JsonSerializer.SerializeToElement(value);
        using var session = new MouseSession(() => { probes++; return focus; },
            expected => expected == focus, _ => permitted,
            input =>
            {
                if (!accepted && input.MouseFlags is not (4 or 16)) return false;
                events.Add(input);
                return true;
            },
            message => { notices.Add(Json(message)); return true; }, () => active, () => now,
            () => throw new InvalidOperationException("Old sender must not read cursor position"),
            (_, _) => throw new InvalidOperationException("Old sender must not place cursor"));
        JsonElement Frame(string kind, int x = 0, int y = 0) =>
            Json(new { type = "mouse", lease, id, seq = sequence + 1, kind, x, y });
        bool Try(string kind, int x = 0, int y = 0, long age = 0)
        {
            var frame = Frame(kind, x, y);
            sequence++;
            return session.Receive(frame, now - age);
        }
        void Renew()
        {
            session.Refresh(false);
            var notice = notices[^1];
            Check(session.Active && notice.Str("id").Ticket() && id != notice.Str("id") &&
                notice.Str("type") == "mouseTarget" && notice.Str("platform") == "windows" &&
                notice.Str("lease") == lease && notice.EnumerateObject().Count() == 4,
                "New mouse ticket contains no local identities or text");
            id = notice.Str("id");
            sequence = 0;
        }
        var ready = Json(new { type = "ready", lease, mouse = true });
        session.Subscribe(Json(new { type = "ready", lease, shortcuts = true }), lease);
        session.Refresh(false);
        session.Subscribe(ready, "wrong");
        session.Refresh(false);
        Check(notices.Count == 0 && probes == 0 && !Try("leftDown"), "Old peer and wrong lease");
        session.Subscribe(ready, lease);
        session.Refresh(true);
        Check(notices.Single().Str("id") == "" && probes == 0 && !session.Active, "Editor excludes mouse");
        Renew();
        session.Refresh(false);
        Check(notices.Count == 2 && !session.NeedsRefresh(Frame("move", 1)) &&
            session.NeedsRefresh(Frame("leftDown")), "Stable target, new click checks text focus");
        now += 130;
        Check(session.NeedsRefresh(Frame("move", 1)), "Motion cannot starve editor polling");

        var down = Frame("leftDown");
        JsonElement Other(string lease, string id, int seq) =>
            Json(new { type = "mouse", lease, id, seq, kind = "leftDown", x = 0, y = 0 });
        Check(!session.Receive(Other("other", id, 1), now) && !session.Receive(Other(lease, "other", 1), now) &&
            !session.Receive(Other(lease, id, 2), now) && Try("leftDown") && !session.Receive(down, now) &&
            !Try("leftDown") && Try("move", -75, 39) && Try("hold") && Try("leftUp") && !Try("leftUp") &&
            !Try("hold") && Try("wheel", 0, 2) && Try("wheel", 0, -1), "Lease, order, replay and drag");
        Check(events.All(e => e.Type == 0) && events is [
            { MouseFlags: 2 }, { MouseFlags: 1, MouseX: -75, MouseY: 39, MouseData: 0 },
            { MouseFlags: 4 }, { MouseFlags: 0x800, MouseData: 240, MouseX: 0, MouseY: 0 },
            { MouseFlags: 0x800, MouseData: -120 }], "Relative mouse, single press, vertical wheel signs");
        events.Clear();
        Check(!Try("position", 10, 20) && !Try("move") && !Try("move", -4097) &&
            !Try("wheel", 1, 1) && !Try("wheel", 0, -13) &&
            !Try("wheel") && !Try("leftDown", 1) && !Try("raw") && !Try("middleDown") &&
            !session.Receive(Json(new { type = "mouse", lease, id, seq = ++sequence, kind = "move", x = 1 }), now) &&
            !session.Receive(Json(new { type = "mouse", lease, id, seq = ++sequence, kind = "leftDown",
                x = 0, y = 0, extra = true }), now) &&
            !session.Receive(Json(new { type = "mouse", lease, id, seq = ++sequence, kind = "move",
                x = 0.5, y = 2 }), now) && events.Count == 0, "Strict numeric fields and command shapes");
        permitted = false;
        Check(!Try("rightDown"), "Local button collision");
        permitted = true;
        accepted = false;
        Check(!Try("leftDown"), "Blocked dispatch");
        accepted = true;
        Check(Try("release") && events.Count == 0, "Only accepted presses are released");
        Check(Try("leftDown") && Try("leftUp") && Try("leftDown") && Try("leftUp") &&
            Try("rightDown") && Try("leftDown") && Try("release") && Try("release") &&
            events.Select(e => (int)e.MouseFlags).SequenceEqual([2, 4, 2, 4, 8, 2, 4, 16]),
            "Double-click, two simultaneous buttons and idempotent cancel");

        Check(Try("leftDown"), "Begin drag");
        var queued = Frame("move", 5);
        session.Refresh(true);
        Check(events[^1].MouseFlags == 4 && !session.Active && notices[^1].Str("id") == "",
            "Editor or password activation releases drag and revokes mouse");
        Renew();
        Check(!session.Receive(queued, now) && Try("rightDown"), "Returning cannot replay a prior drag");
        focus = first with { Window = 11 };
        Check(!Try("move", 2) && events[^1].MouseFlags == 16, "Top-level window changed before next poll");
        Renew();
        Check(Try("leftDown"), "Next window");
        focus = null;
        session.Refresh(false);
        Check(!session.Active && events[^1].MouseFlags == 4, "Protected desktop");
        focus = first with { Generation = 1 };
        Renew();
        Check(Try("leftDown"), "Start long hold");
        now += 400;
        Check(Try("hold"), "Renew held button");
        now += 1200;
        session.Expire();
        Check(events[^1].MouseFlags == 2 && Try("move", 3), "Heartbeat renewed the drag");
        now += 400;
        session.Expire();
        Check(events[^1].MouseFlags == 4 && !Try("leftDown"), "Motion does not extend lost heartbeat");
        Renew();
        Check(Try("rightDown") && !Try("move", 5, age: 501) && events[^1].MouseFlags == 16,
            "Stale queue drops the gesture and unwinds it");
        Renew();
        Check(Try("leftDown"), "Drag before failed injection");
        accepted = false;
        Check(!Try("move", 4) && events[^1].MouseFlags == 4 && !Try("hold"),
            "Blocked movement unwinds only the accepted press and ends the gesture");
        accepted = true;
        Renew();
        Check(Try("leftDown"), "Press before idle");
        active = false;
        session.Interrupt();
        Check(!Try("leftDown") && events[^1].MouseFlags == 4, "Immediate release while worker is busy");
        session.Subscribe(Json(new { type = "idle" }), "");
        active = true;
        Check(!Try("move", 5), "No input while idle");
        session.Subscribe(ready, lease);
        Renew();
        Check(Try("rightDown"), "Drag before disconnect");
        session.Dispose();
        Check(!Try("move", 1) && events[^1].MouseFlags == 16 && !session.Active, "Disconnect cleanup");
    }
}
