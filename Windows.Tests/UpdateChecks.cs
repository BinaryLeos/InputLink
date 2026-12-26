using System.IO;
using System.Security.Cryptography;
using System.Text.Json;
using InputLink;

internal static class UpdateChecks
{
    public static async Task Run()
    {
        var root = Directory.CreateTempSubdirectory("InputLink.Checks.");
        try
        {
            string app = Path.Combine(root.FullName, "app.bin"), package = Path.Combine(root.FullName, "new.bin"),
                backup = Path.Combine(root.FullName, "previous.bak");
            byte[] before = "previous local fixture"u8.ToArray(), after = "next local fixture"u8.ToArray();
            string Hash(byte[] data) => Convert.ToHexStringLower(SHA256.HashData(data));
            bool Install(Func<bool> start) => UpdateInstall.Install(app, package, backup,
                before.Length, Hash(before), after.Length, Hash(after), start);
            void Require(bool ok) { if (!ok) throw new InvalidDataException("Update fixture mismatch."); }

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
