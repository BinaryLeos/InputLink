using System.Diagnostics;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Security.Principal;

namespace InputLink;

// The copy of the running bundle acts as a short-lived installer. It never
// accepts a path, command or URL from a caller. All files are siblings on the
// same volume. A verified release is the only new program we will execute.
internal sealed class UpdateInstall : IDisposable
{
    private const string Gate = @"Local\InputLink.Update";
    private const string Apply = "--inputlink-apply";
    private const string Updated = "--inputlink-updated";
    private const string Recovered = "--inputlink-recovered";
    private readonly string target, directory, token;
    private string Helper => Path.Combine(directory, "Installer.exe");
    private string Manifest => Path.Combine(directory, "release.json");
    private string Backup => Path.Combine(directory, "previous.bak");
    private string Replacement => Path.Combine(directory, "next.exe");
    internal string Package => Path.Combine(directory, "update.bin");
    private bool handedOff;

    private UpdateInstall(string executable, string id)
    {
        target = executable;
        token = id;
        directory = Path.Combine(Path.GetDirectoryName(target)!, ".inputlink-" + token);
    }

    private static string Executable()
    {
        string? path = Environment.ProcessPath;
        if (typeof(UpdateInstall).Assembly.Location.Length != 0 || path == null ||
            !path.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) ||
            path.StartsWith(@"\\", StringComparison.Ordinal) ||
            File.GetAttributes(path).HasFlag(FileAttributes.ReparsePoint) ||
            new DriveInfo(Path.GetPathRoot(path)!).DriveType == DriveType.Network)
            throw new UnauthorizedAccessException();
        using var user = WindowsIdentity.GetCurrent();
        if (new WindowsPrincipal(user).IsInRole(WindowsBuiltInRole.Administrator))
            throw new InvalidOperationException("请以普通用户身份启动。");
        return path;
    }

    internal static UpdateInstall Prepare()
    {
        var stage = new UpdateInstall(Executable(), Fields.Token());
        if (Directory.Exists(stage.directory)) throw new IOException();
        Directory.CreateDirectory(stage.directory);
        return stage;
    }

    private static string Failed => Path.Combine(Preferences.Home, "failed-update.txt");
    internal static bool FailedBefore(string hash) =>
        File.Exists(Failed) && new FileInfo(Failed).Length == hash.Length && File.ReadAllText(Failed) == hash;

    private string Signal(string name) => Gate + "." + token + "." + name;
    public static bool IsInstaller(string[] args) => args.Length > 0 && args[0] == Apply;

    public static bool Installing()
    {
        using var gate = Mutex.TryOpenExisting(Gate, out var existing) ? existing : null;
        return gate != null;
    }

    private static Process Start(string executable, params string[] args)
    {
        var start = new ProcessStartInfo(executable)
        {
            UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = Path.GetDirectoryName(executable)!
        };
        foreach (string arg in args) start.ArgumentList.Add(arg);
        return Process.Start(start) ?? throw new IOException();
    }

    // Both processes participate. The old instance keeps its normal window
    // available if the helper cannot start, or a peer connects during staging.
    internal async Task<bool> HandOff(ReadOnlyMemory<byte> manifest, Func<bool> canRestart)
    {
        await using (var output = new FileStream(Manifest, FileMode.CreateNew, FileAccess.Write))
            await output.WriteAsync(manifest);
        await Task.Run(() => File.Copy(target, Helper));
        using var locked = File.OpenRead(Helper);
        if (!await Task.Run(() => EqualFile(locked, target))) throw new InvalidDataException();
        if (!canRestart()) return false;
        using var ready = new EventWaitHandle(false, EventResetMode.ManualReset, Signal("ready"));
        using var commit = new EventWaitHandle(false, EventResetMode.ManualReset, Signal("commit"));
        using var abort = new EventWaitHandle(false, EventResetMode.ManualReset, Signal("abort"));
        using var helper = Start(Helper, Apply, Environment.ProcessId.ToString(), token);
        try
        {
            if (!await Task.Run(() => ready.WaitOne(12000)) || helper.HasExited)
                throw new IOException();
            if (!canRestart()) return false;
            handedOff = commit.Set();
            return handedOff;
        }
        finally
        {
            if (!handedOff)
            {
                abort.Set();
                await Task.Run(() => helper.WaitForExit(2000));
            }
        }
    }

    private static bool EqualFile(FileStream first, string path)
    {
        using var second = File.OpenRead(path);
        return first.Length == second.Length &&
            SHA256.HashData(first).AsSpan().SequenceEqual(SHA256.HashData(second));
    }

    internal static void VerifyPackage(string path, int size, string hash)
    {
        using var file = File.OpenRead(path);
        VerifyPackage(file, size, hash);
    }

    private static void VerifyPackage(FileStream file, int size, string hash)
    {
        if (size is <= 0 or > Updates.MaxSize || file.Length != size ||
            Convert.ToHexStringLower(SHA256.HashData(file)) != hash)
            throw new InvalidDataException();
    }

    // Hold the authenticated archive open throughout extraction. Only the
    // executable may leave it, at a fixed, fresh staging path. Never overlay
    // preferences or trust data with the defaults intended for a new user.
    internal static (int Size, string Hash) Extract(string path, string destination, int size, string hash)
    {
        using var file = File.OpenRead(path);
        VerifyPackage(file, size, hash);
        file.Position = 0;
        using var zip = new ZipArchive(file, ZipArchiveMode.Read);
        static bool Valid(ZipArchiveEntry entry, string name, int limit) =>
            entry.FullName == name && !entry.IsEncrypted && entry.Length > 0 && entry.Length <= limit &&
            entry.Length == entry.CompressedLength && ((entry.ExternalAttributes >> 16) & 0xf000) is 0 or 0x8000 &&
            (entry.ExternalAttributes & (int)(FileAttributes.Directory | FileAttributes.ReparsePoint)) == 0;
        if (zip.Entries.Count != 2 || !Valid(zip.Entries[0], "InputLink/InputLink.exe", Updates.MaxSize) ||
            !Valid(zip.Entries[1], "InputLink/preferences.json", 1024)) throw new InvalidDataException();
        var executable = zip.Entries[0];
        using var source = executable.Open();
        using var output = new FileStream(destination, FileMode.CreateNew, FileAccess.Write, FileShare.None);
        using var checksum = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        byte[] buffer = new byte[65536];
        int count;
        while ((count = source.Read(buffer)) > 0)
        {
            if (output.Position + count > executable.Length) throw new InvalidDataException();
            output.Write(buffer, 0, count);
            checksum.AppendData(buffer, 0, count);
        }
        if (output.Position != executable.Length) throw new InvalidDataException();
        return (checked((int)executable.Length), Convert.ToHexStringLower(checksum.GetHashAndReset()));
    }

    // The target is the matching, still-running parent executable. Merely
    // passing an installer flag or writing a package cannot authorize a swap.
    internal static void RunHelper(string[] args)
    {
        if (args.Length != 3 || !int.TryParse(args[1], out int pid) ||
            pid == Environment.ProcessId || !Guid.TryParseExact(args[2], "N", out _)) return;
        using var gate = new Mutex(false, Gate, out var single);
        if (!single) return;
        using var parent = Process.GetProcessById(pid);
        string? path = parent.MainModule?.FileName;
        if (path == null) return;
        var stage = new UpdateInstall(path, args[2]);
        string self = Executable();
        if (!StringComparer.OrdinalIgnoreCase.Equals(stage.Helper, self) ||
            File.GetAttributes(stage.directory).HasFlag(FileAttributes.ReparsePoint)) return;
        using var helper = File.OpenRead(self);
        if (!EqualFile(helper, path)) return;
        using var ready = EventWaitHandle.OpenExisting(stage.Signal("ready"));
        using var commit = EventWaitHandle.OpenExisting(stage.Signal("commit"));
        using var abort = EventWaitHandle.OpenExisting(stage.Signal("abort"));
        if (new FileInfo(stage.Manifest).Length is <= 0 or > 16384) return;
        var m = JsonElement.Parse(File.ReadAllBytes(stage.Manifest));
        ReleaseSignature.Verify(m);
        var version = Version.Parse(m.Str("versionName"));
        if (version <= Updates.Current) return;
        var hash = m.Str("sha256");
        int size = m.Num("size");
        var replacement = Extract(stage.Package, stage.Replacement, size, hash);
        if (FileVersionInfo.GetVersionInfo(stage.Replacement).ProductVersion?.Split('+')[0] != version.ToString(3)) return;
        ready.Set();
        if (WaitHandle.WaitAny([commit, abort], 15000) != 0 || !parent.WaitForExit(30000)) return;
        helper.Position = 0;
        string original = Convert.ToHexStringLower(SHA256.HashData(helper));
        int length = checked((int)helper.Length);
        VerifyPackage(path, length, original);
        // The helper runs in the staging directory, not the installed folder.
        string failure = Path.Combine(Path.GetDirectoryName(path)!, "failed-update.txt");
        try
        {
            if (Install(path, stage.Replacement, stage.Backup, length, original,
                replacement.Size, replacement.Hash, () => stage.Launch(false)))
            {
                TryDelete(failure);
                return;
            }
        }
        catch (Exception) when (File.Exists(path))
        {
            // Never replace or start a process that we cannot identify.
            VerifyPackage(path, length, original);
        }
        try
        {
            string marker = Path.Combine(stage.directory, "failure");
            File.WriteAllText(marker, hash);
            File.Move(marker, failure, true);
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
        stage.Launch(true);
    }

    // On false the original is available at its original path. File.Replace
    // may leave only the backup if the second rename fails.
    internal static bool Install(string path, string package, string backup,
        int oldSize, string oldHash, int size, string hash, Func<bool> launch)
    {
        VerifyPackage(path, oldSize, oldHash);
        try
        {
            VerifyPackage(package, size, hash);
            File.Replace(package, path, backup);
            VerifyPackage(path, size, hash);
            if (launch()) return true;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or
            InvalidDataException or System.ComponentModel.Win32Exception) { }
        if (File.Exists(backup))
        {
            VerifyPackage(backup, oldSize, oldHash);
            // Supplying our own discard path avoids Windows leaving an
            // anonymous ~RF*.TMP alongside the portable executable.
            if (File.Exists(path))
            {
                string rejected = package + ".rejected";
                File.Replace(backup, path, rejected);
                TryDelete(rejected);
            }
            else File.Move(backup, path);
        }
        VerifyPackage(path, oldSize, oldHash);
        return false;
    }

    // A running process on slow storage is not evidence of a failed boot.
    // Keep the backup and leave it alone in that case.
    private bool Launch(bool recovered)
    {
        using var started = new EventWaitHandle(false, EventResetMode.ManualReset, Signal("started"));
        using var child = Start(target, recovered ? Recovered : Updated, token);
        for (int i = 0; i < 300; i++)
        {
            if (started.WaitOne(100)) { TryDelete(Backup); return true; }
            if (child.HasExited) return started.WaitOne(0);
        }
        return !child.HasExited;
    }

    internal static EventWaitHandle? RestartSignal(string[] args, out bool recovered)
    {
        recovered = args.Length == 2 && args[0] == Recovered;
        if (args.Length != 2 || !(args[0] == Updated || recovered) ||
            !Guid.TryParseExact(args[1], "N", out _) || !Installing()) return null;
        var stage = new UpdateInstall(Executable(), args[1]);
        if (!EventWaitHandle.TryOpenExisting(stage.Signal("started"), out var signal)) return null;
        _ = Task.Run(async () =>
        {
            for (int i = 0; i < 12; i++)
            {
                await Task.Delay(500);
                if (!Installing()) { stage.Dispose(); return; }
            }
        });
        return signal;
    }

    private static void TryDelete(string path)
    {
        try { File.Delete(path); }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    public void Dispose()
    {
        try
        {
            if (handedOff || !Directory.Exists(directory) ||
                File.GetAttributes(directory).HasFlag(FileAttributes.ReparsePoint)) return;
            TryDelete(Package);
            TryDelete(Replacement);
            TryDelete(Replacement + ".rejected");
            TryDelete(Path.Combine(directory, "failure"));
            TryDelete(Manifest);
            TryDelete(Helper);
            Directory.Delete(directory);
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }
}
