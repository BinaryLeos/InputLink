using System.IO;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Markup;
using System.Windows.Media;
using InputLink;

internal static class UpdateChecks
{
    private static void Require(bool ok) { if (!ok) throw new InvalidDataException("Update fixture mismatch."); }
    private static string Hash(byte[] data) => Convert.ToHexStringLower(SHA256.HashData(data));
    private static void Reject<T>(Action test) where T : Exception
    {
        try { test(); }
        catch (T) { return; }
        throw new InvalidOperationException("Unsafe fixture accepted.");
    }

    private static void Portable(string root)
    {
        string legacy = Path.Combine(root, "legacy"), home = Directory.CreateDirectory(Path.Combine(root, "portable")).FullName;
        string config = Path.Combine(home, "preferences.json"), pairs = Path.Combine(home, "pairings.dpapi");
        using var old = Identity.Load(legacy);
        var peer = new Peer(new string('b', 64), "Fixture", "127.0.0.1", 2222);
        var oldSettings = JsonSerializer.Serialize(new
        {
            ReceiveFiles = false, Mirror = false, Reconnect = false, Paused = true, Size = 31, Port = 6500,
            Last = peer.Id, Trusted = new[] { peer }
        });
        string source = Path.Combine(legacy, "preferences.json");
        File.WriteAllText(source, oldSettings);
        File.WriteAllText(config, "{\"ImportLegacy\":true}");
        var first = Preferences.Load(home, legacy);
        Require(first.Pointer == PointerSettings.Default && first.Pointer.RingTransparency == 50);
        Require(first.Trusted.Single() == peer && first.Last == peer.Id && first.Paused && first.Size == 31 &&
            first.Port == 6500 && !first.ReceiveFiles && first.ChatAttachments && !first.Mirror && !first.Reconnect &&
            !first.ImportLegacy && !first.Receiving && first.LineSpacingPercent == 100 && File.ReadAllText(source) == oldSettings);
        using var migrated = Identity.Load(home);
        Require(Identity.Fingerprint(migrated) == Identity.Fingerprint(old));
        Require(!File.ReadAllText(config).Contains(peer.Id) && !File.ReadAllText(pairs).Contains(peer.Id));
        first.Size = 23;
        first.LineSpacingPercent = 137;
        first.Pointer = new PointerSettings(PointerMode.Always, PointerShape.Arrow, 0x0088cd, 38, 72);
        first.RememberRole(true, false);
        Require(Preferences.Load(home, legacy).Receiving);
        first.RememberRole(true, true);
        var second = Preferences.Load(home, legacy);
        Require(second.Pointer == first.Pointer);
        Require(second.Receiving && second.ReceivePaused && second.Size == 23 && second.LineSpacingPercent == 137 &&
            second.Trusted.Single() == peer);
        second.RememberRole(true, false);
        Require(!Preferences.Load(home, legacy).ReceivePaused);
        second.RememberRole(false, false);
        Require(!Preferences.Load(home, legacy).Receiving && second.Paused);
        second.Trusted.Clear();
        second.Last = "";
        second.Save();
        File.WriteAllText(config, oldSettings);
        var manual = Preferences.Load(home, legacy);
        Require(manual.Trusted.Count == 0 && manual.Last == "" && File.ReadAllText(config) == oldSettings);
        foreach (int value in new[] { 99, 100, 101, 200, 201 })
        {
            File.WriteAllText(config, JsonSerializer.Serialize(new { LineSpacingPercent = value, Mirror = false }));
            var loaded = Preferences.Load(home, legacy);
            Require(loaded.LineSpacingPercent == (value is >= 100 and <= 200 ? value : 100) && !loaded.Mirror);
        }
        foreach (string pointer in new[] { "null", "false", "[]", """{"Mode":"invalid","Size":65,"Shape":-1,"Rgb":"#zzzzzz"}""" })
        {
            File.WriteAllText(config, "{\"Pointer\":" + pointer + ",\"Mirror\":false}");
            var profile = Preferences.Load(home, legacy);
            Require(profile.Pointer == PointerSettings.Default && !profile.Mirror);
        }
        File.WriteAllText(config, """{"Pointer":{"Mode":"Off","Rgb":3368550,"Shape":"Arrow","Size":0}}""");
        Require(Preferences.Load(home, legacy).Pointer == new PointerSettings(PointerMode.Off, PointerShape.Arrow,
            3368550, PointerSettings.Default.Size));
        foreach (var (value, expected) in new[] { ("0", 0), ("100", 100), ("-1", 50), ("101", 50),
            ("null", 50), ("false", 50), ("1.5", 50), ("\"60%\"", 50) })
        {
            File.WriteAllText(config, $$"""{"Pointer":{"Size":37,"RingTransparency":{{value}} } }""");
            Require(Preferences.Load(home, legacy).Pointer ==
                (PointerSettings.Default with { Size = 37, RingTransparency = expected }));
        }
        File.WriteAllText(config, "{broken");
        Reject<JsonException>(() => Preferences.Load(home, legacy));
        Require(File.ReadAllText(config) == "{broken");

        string fresh = Path.Combine(root, "fresh");
        var defaults = Preferences.Load(fresh, legacy);
        Require(!defaults.Receiving && defaults.Mirror && defaults.Trusted.Count == 0);
        File.Copy(pairs, Path.Combine(fresh, "pairings.dpapi"), true);
        Reject<CryptographicException>(() => Preferences.Load(fresh, legacy));
        Console.WriteLine("Portable profile migration, protected pairings, remembered role and manual pause OK");
    }

    private static void LineSpacing()
    {
        // Exercise WPF text layout without showing a window or reading a draft.
        var normal = new FontFamily("Segoe UI, Microsoft YaHei UI");
        const string text = "周六见\r\n下午三点\r\n\r\nInputLink";
        var editor = new TextBox
        {
            Template = (ControlTemplate)XamlReader.Parse("""
                <ControlTemplate xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" TargetType="TextBox">
                    <ScrollViewer Name="PART_ContentHost" Focusable="False" />
                </ControlTemplate>
                """),
            Text = text, TextWrapping = TextWrapping.Wrap, AcceptsReturn = true, UseLayoutRounding = true
        };
        TextOptions.SetTextFormattingMode(editor, TextFormattingMode.Display);
        editor.Select(5, 2);
        var settings = new Preferences();
        double Measure(int percent)
        {
            settings.LineSpacingPercent = percent;
            InputDisplay.Apply(editor, normal, settings);
            editor.Measure(new Size(460, 600));
            editor.Arrange(new Rect(0, 0, 460, 600));
            editor.UpdateLayout();
            Require(editor.LineCount == 4 && editor.GetCharacterIndexFromLineIndex(1) == 5 &&
                editor.GetCharacterIndexFromLineIndex(3) == 13 && editor.Text == text &&
                editor.SelectionStart == 5 && editor.SelectionLength == 2 && editor.FontSize == settings.Size);
            return editor.GetRectFromCharacterIndex(5).Y - editor.GetRectFromCharacterIndex(0).Y;
        }
        foreach (int size in new[] { 14, 19, 23, 32 })
        {
            settings.Size = size;
            double original = Measure(100), next = Measure(101), wider = Measure(137), widest = Measure(200);
            Require(original > 0 && next >= original && wider > next && Math.Abs(widest - original * 2) <= 1 &&
                Measure(100) == original &&
                ReferenceEquals(editor.FontFamily, normal));
        }
        Console.WriteLine("Input spacing, selection, line lookup and native font reset OK");
    }

    private static void Archive(string root)
    {
        string zip = Path.Combine(root, "update.bin"), next = Path.Combine(root, "next.exe");
        string config = Path.Combine(root, "preferences.json");
        File.WriteAllText(config, "keep");
        byte[] data = "MZ test fixture"u8.ToArray();
        const string exe = "InputLink/InputLink.exe", template = "InputLink/preferences.json";
        (int Size, string Hash) Extract(string name = exe, int length = 2, bool extra = false, bool link = false,
            bool tampered = false)
        {
            using (var archive = new ZipArchive(File.Create(zip), ZipArchiveMode.Create))
            {
                var entry = archive.CreateEntry(name, CompressionLevel.NoCompression);
                if (link) entry.ExternalAttributes = unchecked((int)0xa0000000);
                using (var file = entry.Open()) file.Write(data);
                using (var file = archive.CreateEntry(template, CompressionLevel.NoCompression).Open())
                    file.Write(new byte[length]);
                if (extra) archive.CreateEntry(exe);
            }
            byte[] bytes = File.ReadAllBytes(zip);
            return UpdateInstall.Extract(zip, next, bytes.Length, Hash(tampered ? data : bytes));
        }
        Reject<InvalidDataException>(() => Extract("../InputLink.exe"));
        Reject<InvalidDataException>(() => Extract(length: 1025));
        Reject<InvalidDataException>(() => Extract(extra: true));
        Reject<InvalidDataException>(() => Extract(link: true));
        Reject<InvalidDataException>(() => Extract(tampered: true));
        Require(!File.Exists(next));
        Require(Extract() == (data.Length, Hash(data)) && File.ReadAllBytes(next).SequenceEqual(data));
        Reject<IOException>(() => Extract());
        Require(File.ReadAllText(config) == "keep");
        Console.WriteLine("Authenticated ZIP, entry paths, bounds and preservation of existing files OK");
    }

    public static async Task Run()
    {
        var root = Directory.CreateTempSubdirectory("InputLink.Checks.");
        try
        {
            string app = Path.Combine(root.FullName, "app.bin"), package = Path.Combine(root.FullName, "new.bin"),
                backup = Path.Combine(root.FullName, "previous.bak");
            byte[] before = "previous local fixture"u8.ToArray(), after = "next local fixture"u8.ToArray();
            bool Install(Func<bool> start) => UpdateInstall.Install(app, package, backup,
                before.Length, Hash(before), after.Length, Hash(after), start);

            Portable(root.FullName);
            LineSpacing();
            Archive(root.FullName);
            await File.WriteAllBytesAsync(app, before);
            await File.WriteAllBytesAsync(package, new byte[after.Length]);
            bool invoked = false;
            Require(!Install(() => invoked = true) && !invoked);
            Require(File.ReadAllBytes(app).SequenceEqual(before));
            await File.WriteAllBytesAsync(package, after);
            Require(!Install(() => { invoked = true; return false; }) && invoked);
            Require(File.ReadAllBytes(app).SequenceEqual(before) && !File.Exists(backup));
            await File.WriteAllBytesAsync(package, after);
            Require(Install(() => File.ReadAllBytes(app).SequenceEqual(after)));
            Require(File.ReadAllBytes(backup).SequenceEqual(before));

            try
            {
                ReleaseSignature.Verify(JsonElement.Parse("{}"));
                throw new InvalidOperationException("Unsigned manifest accepted.");
            }
            catch (InvalidDataException) { }
            var update = new Updates();
            update.Resumed(false);
            Require(update.ActionText == "检查更新" && !update.Available && update.Latest == Updates.Current);
            update.Resumed(true);
            Require(update.ActionText == "重试");
            Console.WriteLine("Single-file install, failed boot rollback, unsigned manifest and corrupt package checks OK");
        }
        finally { root.Delete(true); }
    }
}
