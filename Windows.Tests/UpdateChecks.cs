using System.IO;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Text.Json;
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
        Require(first.Trusted.Single() == peer && first.Last == peer.Id && first.Paused && first.Size == 31 &&
            first.Port == 6500 && !first.ReceiveFiles && first.ChatAttachments && !first.Mirror && !first.Reconnect &&
            !first.ImportLegacy && !first.Receiving && File.ReadAllText(source) == oldSettings);
        using var migrated = Identity.Load(home);
        Require(Identity.Fingerprint(migrated) == Identity.Fingerprint(old));
        Require(!File.ReadAllText(config).Contains(peer.Id) && !File.ReadAllText(pairs).Contains(peer.Id));
        first.Size = 23;
        first.RememberRole(true, false);
        Require(Preferences.Load(home, legacy).Receiving);
        first.RememberRole(true, true);
        var second = Preferences.Load(home, legacy);
        Require(second.Receiving && second.ReceivePaused && second.Size == 23 && second.Trusted.Single() == peer);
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
