using System.IO;
using System.Text.Json;
using InputLink;

internal static class DesktopStreamChecks
{
    private static void Check(bool ok, string reason)
    {
        if (!ok) throw new InvalidOperationException(reason);
    }

    internal static void Run(string home)
    {
        var screen = new MouseScreen(1, 0, 0, 1920, 1080);
        var other = screen with { Handle = 2, Left = screen.Width };
        Check(DesktopFormat.Fit(screen, false) == new DesktopFormat(960, 540, 1800000), "Default 540p");
        Check(DesktopFormat.Fit(screen, true) == new DesktopFormat(640, 360, 800000), "Weak link 360p");
        Check(DesktopFormat.Fit(screen with { Height = 1200 }, false).Height == 600, "16:10 aspect");
        Check(DesktopFormat.Fit(screen with { Width = 1080, Height = 1920 }, true).Width == 360, "Portrait");
        var rate = new DesktopRate(false);
        for (int ms = 0; ms < 1200; ms += 100) rate.Observe(ms, 300);
        Check(!rate.Low, "Ignore cold start");
        rate.Observe(1300, 200);
        rate.Observe(1333, 30);
        Check(!rate.Low, "Isolated stall");
        for (int ms = 1400; ms < 2000; ms += 120) rate.Observe(ms, 135);
        Check(rate.Low, "Sustained lag");
        for (int ms = 3000; ms < 10000; ms += 40) rate.Observe(ms, 35);
        Check(rate.Low, "Hold down to avoid repeated resolution changes");
        rate.Observe(10000, 98);
        rate.Observe(20000, 40);
        Check(rate.Low, "One good sample after a long pause");
        for (int ms = 20040; ms <= 28100; ms += 40) rate.Observe(ms, 42);
        Check(!rate.Low, "Recovered link");
        var jitter = new DesktopRate(true);
        for (int ms = 1200; ms <= 9200; ms += 40)
            jitter.Observe(ms, ms % 1000 == 0 ? 140 : ms % 120 == 0 ? 76 : 60);
        Check(!jitter.Low, "Occasional scheduling delays cannot keep a healthy link at 360p");
        var busy = new DesktopRate(true);
        for (int ms = 1200; ms <= 9200; ms += 40)
            busy.Observe(ms, ms % 200 == 0 ? 100 : 45);
        Check(busy.Low, "Frequent delays prevent upshift");

        using var wire = new Wire(Path.Combine(home, "desktop-check"));
        long now = 1;
        var notices = new List<JsonElement>();
        bool Send(object data) { notices.Add(JsonSerializer.SerializeToElement(data)); return true; }
        var focus = new MouseTarget(2, 3, 4);
        var pointer = new MousePosition(screen, 5, 10);
        using var mouse = new MouseSession(() => focus, t => t == focus, _ => true, _ => true, Send,
            () => true, () => now, () => pointer, (_, _) => false);
        var desktop = new DesktopSession(wire, "test", Send, mouse.DesktopScreen, () => {},
            (_, _) => throw new InvalidOperationException("Never open a source without a media connection"));
        mouse.DesktopInvalidated = desktop.Cancel;
        string lease = Fields.Token(), token = Fields.Token();
        mouse.Subscribe(JsonSerializer.SerializeToElement(new { type = "ready", lease, mouse = true, mouseMap = true }), lease);
        mouse.Refresh(false);
        string id = notices.First(n => n.Str("type") == "mouseTarget").Str("id");
        JsonElement Request(string grant, bool start = true) =>
            JsonSerializer.SerializeToElement(new { type = "desktop", lease = grant, id, token, start, low = false });
        desktop.Subscribe(lease, false);
        desktop.Configure(new(screen, "fake"));
        int before = notices.Count;
        desktop.Receive(Request(lease));
        Check(notices.Count == before, "Old peers do not negotiate video");
        desktop.Subscribe(lease, true);
        desktop.Configure(null);
        desktop.Receive(Request(lease));
        Check(!desktop.Enabled && !notices.Last().Flag("allowed"), "Opt-in required");
        desktop.Configure(new(other, "other"));
        desktop.Receive(Request(lease));
        Check(notices.Last().Str("state") == "other", "No sharing across equal-size monitors");
        desktop.Configure(new(screen, "fake"));
        desktop.Receive(Request("stale"));
        Check(notices.Last().Flag("allowed"), "Ignore stale lease");
        desktop.Receive(Request(lease));
        Check(notices.Last().Str("state") == "ready" && !desktop.Streaming, "Grant alone cannot capture");
        desktop.Receive(Request(lease, false));
        Check(notices.Last().Str("state") == "gone", "Exit interrupted pending handshake");
        token = Fields.Token();
        desktop.Receive(Request(lease));
        now += 700;
        Check(mouse.DesktopScreen(lease, id) == null, "Stalled editor is not a valid target");
        mouse.Refresh(false);
        mouse.Refresh(true);
        Check(mouse.DesktopScreen(lease, id) == null && notices.Any(m => m.Str("token") == token &&
            m.Str("state") == "gone"), "Editor invalidates media independently of mouse position");
        Console.WriteLine("Desktop authorization, expiry, monitor scope, 540p/360p and recovery OK");
    }
}
