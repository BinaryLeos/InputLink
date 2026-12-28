using InputLink;
using Rect = System.Windows.Rect;

internal static class TaskbarIconsChecks
{
    private static void Check(bool ok, string label)
    {
        if (!ok) throw new InvalidOperationException(label);
    }

    internal static void Run()
    {
        var screen = new MouseScreen(3, -1920, -80, 1920, 1080);
        var bar = new MouseWindow("bar", 0, 1020, 1920, 1080);
        Check(MouseTaskbar.Clip(screen, bar, new Rect(-1840, 941, 61, 58)) is
            { Left: 80, Top: 1021, Right: 141, Bottom: 1079 }, "Translate a secondary taskbar to screen pixels");
        Check(MouseTaskbar.Clip(screen, bar, new Rect(-1930, 939, 61, 62)) is
            { Left: 0, Top: 1020, Right: 51, Bottom: 1080 }, "Clip a button to the visible bar");
        Check(MouseTaskbar.Clip(screen, bar, Rect.Empty) == null &&
            MouseTaskbar.Clip(screen, bar, new Rect(-35, 0, 36, 12)) == null &&
            MouseTaskbar.Clip(screen, bar, new Rect(-1, 941, 60, 58)) == null, "Reject offscreen and sliver buttons");
        Check(MouseTaskbar.AppId("Appid: Example_0!App") == "Example_0!App" &&
            MouseTaskbar.AppId(@"Appid: D:\Program Files\Example.exe") == @"D:\Program Files\Example.exe",
            "Recognize packaged, registered and local executable identities");
        foreach (var invalid in new[] { "", "StartButton", "Appid:", "Appid: shell:other", @"Appid: \\host\p.exe",
            @"Appid: ..\other.exe", "Appid: file://test", @"Appid: D:\file.txt", @"Appid: D:\file:other.exe",
            @"Appid: D:\folder\..\other.exe", @"Appid: D:\folder\.\other.exe" })
            Check(MouseTaskbar.AppId(invalid) == null, "Invalid or non-app automation ID");
        Check(MouseTaskbar.ProgramName("org.example.App.Sample Client") == "Sample Client" &&
            MouseTaskbar.ProgramName("org.example.Sample Client") == null &&
            MouseTaskbar.ProgramName("org.example.App.") == null,
            "Keep the full executable component for an unregistered application");
        Check(MouseTaskbar.Read(screen, bar, 3, () => false).Length == 0, "No access after revocation");
        Console.WriteLine("Taskbar automation IDs and physical button clipping OK");
    }
}
