namespace InputLink;

// The shell and chat clients need a file path that remains valid after Ctrl+V.
// Offer documents and media only. Other extensions remain available via Save As.
internal static class DraftFiles
{
    private static readonly object Gate = new();
    private static readonly HashSet<string> Types = new(StringComparer.OrdinalIgnoreCase)
    {
        ".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic", ".heif", ".bmp", ".avif", ".tif", ".tiff",
        ".txt", ".md", ".pdf", ".csv", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".rtf",
        ".zip", ".7z", ".rar", ".tar", ".gz", ".mp3", ".wav", ".mp4", ".m4a", ".mov", ".mkv", ".webm"
    };

    internal static bool Allowed(string name)
    {
        if (name.Length is 0 or > 120 || name[0] is '.' or ' ' || Path.GetFileName(name) != name ||
            name.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0 || !Types.Contains(Path.GetExtension(name)))
            return false;
        var stem = name.Split('.')[0].TrimEnd().ToUpperInvariant();
        return stem is not ("CON" or "PRN" or "AUX" or "NUL" or "CONIN$" or "CONOUT$") &&
            !(stem.Length == 4 && (stem.StartsWith("COM") || stem.StartsWith("LPT")) && "0123456789¹²³".Contains(stem[3]));
    }

    private static string Root => Path.Combine(Preferences.Home, "Drafts");
    private static bool Ordinary(FileSystemInfo entry) => (entry.Attributes & FileAttributes.ReparsePoint) == 0;

    private static (long Size, int Count) Sweep(DirectoryInfo root, bool all)
    {
        long size = 0;
        int count = 0;
        foreach (var dir in root.EnumerateDirectories())
        {
            if (!Guid.TryParseExact(dir.Name, "N", out _) || !Ordinary(dir)) continue;
            foreach (var item in dir.EnumerateFiles())
            {
                if (!Ordinary(item) || !Allowed(item.Name)) continue;
                if (all || item.LastWriteTimeUtc < DateTime.UtcNow.AddMinutes(-30))
                {
                    try { item.Delete(); continue; }
                    catch (IOException) { }
                    catch (UnauthorizedAccessException) { }
                }
                size += item.Length;
                count++;
            }
            if (!dir.EnumerateFileSystemInfos().Any()) dir.Delete();
        }
        return (size, count);
    }

    internal static void Clean(bool all = false)
    {
        lock (Gate)
        {
            try
            {
                var root = new DirectoryInfo(Root);
                if (root.Exists && Ordinary(root)) Sweep(root, all);
            }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }
    }

    internal static string? Stage(ReceivedFile file)
    {
        if (!Allowed(file.Name) || file.Expiry <= DateTime.UtcNow ||
            file.Data.Length is < 1 or > ReceivedFile.Max) return null;
        lock (Gate)
        {
            var root = Directory.CreateDirectory(Root);
            if (!Ordinary(root)) return null;
            var (size, count) = Sweep(root, false);
            if (size + file.Data.Length > 128 * 1024 * 1024 || count >= 64) return null;
            var dir = root.CreateSubdirectory(Fields.Token());
            if (!Ordinary(dir)) return null;
            string path = Path.Combine(dir.FullName, file.Name);
            using var output = new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None);
            output.Write(file.Data);
            return path;
        }
    }
}
