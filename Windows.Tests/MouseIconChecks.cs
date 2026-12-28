using System.Security.Cryptography;
using System.Text.Json;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using InputLink;

// Synthetic icons, monitor and windows. No queries to real applications.
internal static class MouseIconChecks
{
    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }

    internal static void Run()
    {
        Conversion();
        Frames();
        Interruption();
        Capacity();
        Console.WriteLine("Mouse ARGB icons, incremental frames, bar bounds and cache isolation OK");
    }

    private static byte[] Pixels(int id)
    {
        var bytes = new byte[4096];
        bytes[0] = 255;
        bytes[1] = (byte)id;
        bytes[2] = (byte)(id >> 8);
        return bytes;
    }

    private static void Conversion()
    {
        var data = new byte[4096];
        data[0] = 10;
        data[1] = 30;
        data[2] = 224;
        data[3] = 64;
        data[5] = 255;
        data[^1] = 255;
        data[^2] = 77;
        var bytes = MouseIcons.Pixels(BitmapSource.Create(32, 32, 96, 96, PixelFormats.Bgra32, null, data, 128));
        Check(bytes is { Length: 4096 } && bytes.AsSpan(0, 8).SequenceEqual(new byte[] { 64, 224, 30, 10, 0, 0, 0, 0 })
            && bytes[^4] == 255 && bytes[^3] == 77, "Straight alpha, ARGB order, transparent RGB and row order");
        var premultiplied = MouseIcons.Pixels(BitmapSource.Create(1, 1, 96, 96, PixelFormats.Pbgra32,
            null, new byte[] { 0, 0, 128, 128 }, 4));
        Check(premultiplied is { Length: 4096 } && premultiplied[0] == 128 && premultiplied[1] == 255 &&
            premultiplied[^3] == 255, "Unpremultiply and resize");
        var shared = System.Drawing.SystemIcons.Application.Handle;
        Check(MouseIcons.FromHandle(0) == null && MouseIcons.FromHandle(shared) is { Length: 4096 } &&
            MouseIcons.FromHandle(shared) is { Length: 4096 }, "Never destroy a borrowed icon");
    }

    private static void Drain(MouseIconCache cache) =>
        Check(Task.WaitAll([cache.Windows, cache.Bars], 3000), "Icon workers timed out");

    private static MouseWindow Window(int key, int x = 0) =>
        new("window", x, 0, x + 1, 200) { Source = new(key, 2, 3) };
    private static MouseWindow Bar => new("bar", 0, 550, 800, 600) { Source = new(777, 4, 5) };

    private static void Frames()
    {
        var target = new MouseTarget(22, 4, 0);
        var cursor = new MousePosition(new MouseScreen(1, 0, 0, 800, 600), 7, 8);
        MouseWindow[] rows = [Window(17), Window(23, 2), Bar];
        long time = 0;
        int windowReads = 0, barReads = 0;
        bool mta = false;
        var cache = new MouseIconCache((source, _) =>
        {
            windowReads++;
            return Pixels((int)source.Handle);
        }, (_, _, _, _) =>
        {
            barReads++;
            mta = Thread.CurrentThread.GetApartmentState() == ApartmentState.MTA;
            return [new(0, 549, 40, 600, Pixels(2)), new(0, 550, 801, 600, Pixels(3)),
                new(1, 550, 1, 600, Pixels(4)), new(40, 550, 80, 600, []),
                new(80, 550, 120, 600, new byte[4096]), new(120, 550, 160, 600, Pixels(17))];
        }, () => time);
        const string lease = "icon-test";
        static JsonElement Json(object value) => JsonSerializer.SerializeToElement(value);
        var frames = new List<JsonElement>();
        using var session = new MouseSession(() => target, focus => focus == target, _ => false, _ => false,
            frame => { frames.Add(Json(frame)); return true; }, () => true, () => time, () => cursor,
            (_, _) => false, (_, _, _, icons) => rows.Select(r => icons ? r : r with { Source = default }).ToArray(), cache);
        void Poll()
        {
            time += 130;
            session.Refresh(false);
            Check(session.LayoutTask.Wait(3000), "Layout timed out");
            Drain(cache);
        }
        JsonElement Ready(bool windows, bool icons) =>
            Json(new { type = "ready", lease, mouse = true, mouseMap = true, mouseWindows = windows, mouseIcons = icons });
        session.Subscribe(Ready(false, true), lease);
        Poll();
        session.Subscribe(Ready(true, false), lease);
        Poll();
        Check(windowReads == 0 && barReads == 0 && frames[^1].GetProperty("windows")[0].EnumerateObject().Count() == 5,
            "No icon lookup without both negotiated capabilities");
        var ready = Ready(true, true);
        session.Subscribe(ready, lease);
        Poll();
        Check(!frames[^1].TryGetProperty("icons", out _) && windowReads == 2 && barReads == 1 && mta,
            "Geometry is available before the independent icon scans");
        Poll();
        var frame = frames[^1];
        var windows = frame.GetProperty("windows");
        var icons = frame.GetProperty("icons");
        string hash = Convert.ToHexStringLower(SHA256.HashData(Pixels(17)));
        Check(frame.EnumerateObject().Count() == 7 && icons.GetArrayLength() == 2 &&
            icons[0].GetString() == Convert.ToBase64String(Pixels(17)) && windows[0].Str("icon") == hash &&
            windows[0].EnumerateObject().Count() == 6 && windows[2].EnumerateObject().Count() == 6,
            "One padded payload per distinct icon, no native identities");
        var items = windows[2].GetProperty("items");
        Check(items.GetArrayLength() == 1 && items[0].Num("left") == 120 && items[0].Num("top") == 550 &&
            items[0].Num("right") == 160 && items[0].Num("bottom") == 600 && items[0].Str("icon") == hash &&
            items[0].EnumerateObject().Count() == 5, "Button bounds and window reuse the same pixels");
        int count = frames.Count;
        Poll();
        Check(frames.Count == count, "Same button content and geometry are not retransmitted");
        rows[0] = Window(17, 15);
        Poll();
        Check(frames.Count == count + 1 && frames[^1].GetProperty("windows")[0].Str("icon") == hash &&
            !frames[^1].TryGetProperty("icons", out _), "Movement uses references only");
        rows = [Window(23, 2)];
        Poll();
        rows = [Window(17), Window(23, 2)];
        Poll();
        Poll();
        Check(frames[^1].GetProperty("icons").GetArrayLength() == 1 &&
            frames[^1].GetProperty("icons")[0].GetString() == Convert.ToBase64String(Pixels(17)),
            "Reattach pixels after the previous frame stopped using them");
        rows = [];
        Poll();
        Check(frames[^1].GetProperty("windows").GetArrayLength() == 0, "Empty frame forgets icons");
        rows = [Window(17)];
        Poll();
        Poll();
        Check(frames[^1].GetProperty("icons").GetArrayLength() == 1, "Empty desktop recovery");
        string old = frames[^1].Str("id");
        session.Subscribe(ready, lease);
        Poll();
        Poll();
        Check(frames[^1].Str("id") != old && frames[^1].GetProperty("icons").GetArrayLength() == 1,
            "Fresh subscription cannot depend on the previous cache");
    }

    private static void Interruption()
    {
        var screen = new MouseScreen(1, 0, 0, 800, 600);
        using var started = new ManualResetEventSlim();
        using var proceed = new ManualResetEventSlim();
        int calls = 0;
        var cache = new MouseIconCache((_, _) => throw new InvalidOperationException(), (_, _, _, live) =>
        {
            if (++calls == 1)
            {
                started.Set();
                proceed.Wait(3000);
            }
            return [new(0, 550, 50, 600, Pixels(calls))];
        }, () => 100);
        MouseWindow[] rows = [Window(20), Bar];
        Check(cache.Decorate(screen, rows.ToArray(), () => true).Count == 0 && started.Wait(2000),
            "Blocked shell and failed window reads leave outlines usable");
        cache.Clear();
        screen = screen with { Handle = 2, Left = 800 };
        Check(cache.Decorate(screen, rows.ToArray(), () => true).Count == 0 && calls == 1,
            "Renewing a subscription does not pile up background UIA scans");
        proceed.Set();
        Drain(cache);
        Check(cache.Decorate(screen, rows.ToArray(), () => true).Count == 0,
            "A delayed icon cannot fill an identical slot on a different screen");
        Drain(cache);
        var images = cache.Decorate(screen, rows.ToArray(), () => true);
        Check(calls == 2 && images.Count == 1 && images.Values.Single().SequenceEqual(Pixels(2)),
            "Shell worker recovers and publishes only the current result");
    }

    private static void Capacity()
    {
        var screen = new MouseScreen(1, 0, 0, 800, 600);
        var cache = new MouseIconCache((source, _) => Pixels((int)source.Handle), (_, _, _, _) =>
            Enumerable.Range(0, 70).Select(i => new MouseBarIcon(i, 550, i + 1, 575, Pixels(300 + i))).ToArray(),
            () => 100);
        MouseWindow[] rows = [.. Enumerable.Range(1, 127).Select(i => Window(i, i)), Bar];
        for (int pass = 0; pass < 11; pass++)
        {
            cache.Decorate(screen, rows.ToArray(), () => true);
            Drain(cache);
        }
        var images = cache.Decorate(screen, rows, () => true);
        Check(images.Count == 191 && rows[^1].Items?.Length == 64 && rows.All(row => row.Source == default),
            "Bounded 128 rows, 64 buttons, stripped local handles and incremental lookup");
    }
}
