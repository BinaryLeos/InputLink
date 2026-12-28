using System.Text.Json;
using InputLink;

// Synthetic coordinates only. No system window enumeration or user input.
internal static class MouseWindowChecks
{
    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }

    internal static void Run()
    {
        Geometry();
        Subscription();
        Console.WriteLine("Mouse window geometry, Z order, taskbars, negotiation and asynchronous cancellation OK");
    }

    private static void Geometry()
    {
        Check(!NativeEdit.LayoutEligible(false, false, 0, false) &&
            !NativeEdit.LayoutEligible(true, true, 0, false) &&
            !NativeEdit.LayoutEligible(true, false, 0x80, false) &&
            !NativeEdit.LayoutEligible(true, false, 0x08000000, false) &&
            !NativeEdit.LayoutEligible(true, false, 0x20, false) &&
            NativeEdit.LayoutEligible(true, false, 0x08000080, true), "Hidden, minimized and overlay filtering");
        var screen = new MouseScreen(7, -800, -120, 800, 600);
        var layout = new MouseLayout(screen);
        layout.Add("active", -880, -180, -400, 200);
        layout.Add("window", -400, -120, 700, 200);
        layout.Add("window", -701, -30, -170, 175); // Fully covered by two different windows.
        layout.Add("window", -780, 100, 0, 1000);   // Partially covered.
        layout.Add("window", 0, 100, 1920, 780);    // Adjacent monitor.
        layout.Add("window", 0, -120, -200, 30);    // Invalid bounds.
        Check(layout.BackToFront().SequenceEqual([
            new MouseWindow("window", 20, 220, 800, 600),
            new MouseWindow("window", 400, 0, 800, 320),
            new MouseWindow("active", 0, 0, 400, 320)]), "Clipping, negative origin, overlap and drawing order");

        foreach (var edge in new[] { new MouseWindow("bar", 0, 0, 800, 60), new("bar", 0, 540, 800, 600),
            new("bar", 0, 0, 60, 600), new("bar", 740, 0, 800, 600) })
        {
            var taskbar = new MouseLayout(screen);
            taskbar.Add("bar", edge.Left - 800, edge.Top - 120, edge.Right - 800, edge.Bottom - 120,
                p => p.X is >= -800 and < 0 && p.Y is >= -120 and < 480);
            taskbar.Add("active", -810, -128, 8, 488);
            Check(taskbar.BackToFront() is [{ Kind: "active" }, var visible] && visible == edge &&
                taskbar.Complete, "Visible horizontal or vertical taskbar above another window");
        }
        var hidden = new MouseLayout(screen);
        hidden.Add("bar", -800, 478, 0, 538);
        hidden.Add("bar", -800, 420, 0, 480, _ => false);
        hidden.Add("active", -800, -120, 0, 480);
        hidden.Add("bar", -800, 420, 0, 480);
        Check(hidden.BackToFront() is [{ Kind: "active" }], "Auto-hide, unexposed shell or fullscreen coverage");
        var busy = new MouseLayout(screen);
        for (int i = 0; i < 250; i++) busy.Add("window", i - 800, 0, i - 799, 100);
        Check(busy.Complete && busy.BackToFront() is { Length: 128 } rows && rows[0].Left == 127 &&
            rows[^1].Left == 0, "Bounded topmost 128 windows");
    }

    private static void Subscription()
    {
        const string lease = "layout-test";
        var target = new MouseTarget(1, 2, 0);
        var cursor = new MousePosition(new MouseScreen(7, 0, 0, 800, 600), 50, 50);
        var frames = new List<JsonElement>();
        MouseWindow[] rows = [new("active", 0, 1, 500, 319), new("bar", 0, 540, 800, 600)];
        int scans = 0, moves = 0;
        long time = 10;
        bool busy = false, fail = false;
        using var started = new ManualResetEventSlim();
        using var proceed = new ManualResetEventSlim();
        static JsonElement Json(object value) => JsonSerializer.SerializeToElement(value);
        using var session = new MouseSession(() => target, t => t == target, _ => true,
            input => { if (input.MouseFlags == 1) moves++; return true; },
            obj => { frames.Add(Json(obj)); return true; }, () => true, () => time, () => cursor, (_, _) => true,
            (screen, active, live, icons) =>
            {
                Check(!icons, "Window-only sender must not request icon sources");
                scans++;
                if (fail) throw new InvalidOperationException();
                if (busy) { started.Set(); proceed.Wait(3000); }
                return rows.ToArray();
            });
        void Drain() => Check(session.LayoutTask.Wait(4000), "Layout scan timed out");
        void Poll(long milliseconds = 130)
        {
            time += milliseconds;
            session.Refresh(false);
            Drain();
        }
        foreach (bool map in new[] { false, true })
        {
            session.Subscribe(Json(new { type = "ready", lease, mouse = true, mouseMap = map, mouseWindows = !map }), lease);
            Poll();
            Check(scans == 0, "Older map sender or no map grant never scans");
        }
        frames.Clear();
        var ready = Json(new { type = "ready", lease, mouse = true, mouseMap = true, mouseWindows = true });
        session.Subscribe(ready, lease);
        Poll();
        string id = frames[0].Str("id");
        var message = frames[^1];
        Check(frames.Count == 3 && frames[1].Str("type") == "mousePosition" && message.Str("type") == "mouseWindows" &&
            message.Str("lease") == lease && message.Str("id") == id && message.Num("width") == 800 &&
            message.Num("height") == 600 && message.EnumerateObject().Count() == 6, "Ticket and position before layout");
        var item = message.GetProperty("windows")[0];
        Check(item.EnumerateObject().Count() == 5 && item.Str("kind") == "active" && item.Num("left") == 0 &&
            item.Num("top") == 1 && item.Num("right") == 500 && item.Num("bottom") == 319, "Only anonymous bounds");
        Poll();
        Check(scans == 2 && frames.Count == 3, "Deduplicate identical layout on physical poll");
        bool Mouse(int seq, string kind, int x = 0) =>
            session.Receive(Json(new { type = "mouse", lease, id, seq, kind, x, y = 0 }), time);
        Check(Mouse(1, "leftDown"), "Start drag");
        rows = [new("active", 11, 0, 511, 318)];
        time += 130;
        Check(Mouse(2, "move", 11), "Move without waiting for layout");
        Drain();
        rows = [];
        time += 50;
        Check(Mouse(3, "move", 10) && Mouse(4, "leftUp"), "Finish drag");
        Drain();
        Check(frames.Count == 5 && frames[^1].GetProperty("windows").GetArrayLength() == 0,
            "Drag refresh and explicit clearing of an empty desktop");
        fail = true;
        Poll();
        fail = false;
        rows = [new("window", 20, 20, 400, 400)];
        Poll();
        Check(frames.Count == 6, "Recover after a failed scan");
        busy = true;
        time += 130;
        session.Refresh(false);
        Check(started.Wait(2000) && Mouse(5, "move", 1) && moves == 3, "Busy scan does not stall input");
        cursor = cursor with { Screen = cursor.Screen with { Handle = 8, Left = 800 } };
        session.Refresh(false);
        proceed.Set();
        Drain();
        Check(frames[^1].Str("type") == "mousePosition", "Old screen result dropped even with equal resolution");
        busy = false;
        Poll();
        Check(frames[^1].Str("type") == "mouseWindows" && frames[^1].Str("id") != id,
            "First layout on the new monitor is sent even if unchanged");
        id = frames[^1].Str("id");
        int index = frames.Count;
        Check(Mouse(1, "leftDown"), "Start equal-size monitor drag");
        cursor = cursor with { Screen = cursor.Screen with { Handle = 7, Left = 0 } };
        Check(Mouse(2, "move", -1), "Cross displays without changing ticket");
        Drain();
        Check(frames[index].Str("type") == "mousePosition" && frames[index].Str("id") == id &&
            frames[index + 1].GetProperty("windows").GetArrayLength() == 0 &&
            frames[index + 2].GetProperty("windows").GetArrayLength() == 1 && Mouse(3, "leftUp"),
            "Clear prior monitor immediately before the replacement arrives");
        Drain();
        int before = scans;
        session.Refresh(true);
        session.PollPosition();
        session.Subscribe(Json(new { type = "idle" }), "");
        Poll();
        Check(scans == before && !session.Active, "Editor and idle revoke geometry access");
    }
}
