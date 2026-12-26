using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace InputLink;

// WeChat exposes a selected draft picture as one CF_HDROP file. This is an
// explicit copy operation, never a clipboard listener. Do not inspect the old
// clipboard or replace whatever the user copies afterwards.
internal static class SelectedPicture
{
    [DllImport("user32.dll")] private static extern uint GetClipboardSequenceNumber();
    [DllImport("user32.dll")] private static extern nint GetClipboardOwner();
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(nint hwnd, out int pid);
    [DllImport("user32.dll")] private static extern bool OpenClipboard(nint owner);
    [DllImport("user32.dll")] private static extern bool CloseClipboard();
    [DllImport("user32.dll")] private static extern nint GetClipboardData(uint format);
    [DllImport("shell32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern uint DragQueryFileW(nint drop, uint index, StringBuilder? name, uint length);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern uint GetFinalPathNameByHandleW(SafeFileHandle handle, StringBuilder name, uint length, uint flags);

    private static string? ReadPath(uint previous, int pid)
    {
        var seq = GetClipboardSequenceNumber();
        if (seq == 0 || seq == previous || !OpenClipboard(0)) return null;
        try
        {
            if (GetWindowThreadProcessId(GetClipboardOwner(), out var owner) == 0 || owner != pid) return null;
            var drop = GetClipboardData(15);
            if (drop == 0 || DragQueryFileW(drop, uint.MaxValue, null, 0) != 1) return null;
            var name = new StringBuilder(1024);
            if (DragQueryFileW(drop, 0, name, 1024) is 0 or >= 1023 || GetClipboardSequenceNumber() != seq)
                return null;
            return name.ToString();
        }
        finally { CloseClipboard(); }
    }

    internal static bool LocalImage(string path) =>
        path.Length is > 4 and < 1023 && char.IsAsciiLetter(path[0]) && path[1] == ':' && path[2] == '\\' &&
        !path.AsSpan(2).Contains(':') && !path.Contains('/') && !path.Contains("..") &&
        Path.GetFullPath(path) == path &&
        Path.GetExtension(path).ToLowerInvariant() is ".png" or ".jpg" or ".jpeg" or ".bmp";

    internal static FileStream? OpenLocal(string path)
    {
        if (!LocalImage(path) || new DriveInfo(path[..3]).DriveType != DriveType.Fixed) return null;
        // Never ask a network share, cloud placeholder or link to supply bytes.
        var parents = new Stack<string>();
        for (string? pathPart = path; pathPart != null; pathPart = Path.GetDirectoryName(pathPart))
            parents.Push(pathPart);
        foreach (var part in parents)
            if ((File.GetAttributes(part) & (FileAttributes.Offline | FileAttributes.ReparsePoint | FileAttributes.Device)) != 0)
                return null;
        var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
        try
        {
            var final = new StringBuilder(1100);
            if (GetFinalPathNameByHandleW(stream.SafeFileHandle, final, 1100, 0) is > 0 and < 1100 &&
                final.ToString().Equals(@"\\?\" + path, StringComparison.OrdinalIgnoreCase) &&
                stream.Length is > 0 and <= ReceivedFile.Max) return stream;
        }
        catch { stream.Dispose(); throw; }
        stream.Dispose();
        return null;
    }

    internal static byte[]? Copy(AutomationEdit box, TextSnapshot original, DraftImages.Tile tile, int pid,
        Func<bool> focused, Func<bool> live)
    {
        var pos = tile.Position;
        if (!box.Mixed || pos < 0 || pos >= original.Text.Length || original.Text[pos] != '\uFFFC') return null;
        var selected = new TextSnapshot(original.Text, pos, pos + 1);
        bool Same() => focused() && box.Read() == selected;
        string? path = null;
        try
        {
            if (!box.Write(original, selected, () => live() && focused()) || !Same()) return null;
            uint seq = GetClipboardSequenceNumber();
            if (seq == 0 || !NativeEdit.CopyPicture(() => live() && Same() && GetClipboardSequenceNumber() == seq))
                return null;
            for (int i = 0; i < 20 && live(); i++)
            {
                Thread.Sleep(35);
                if (GetClipboardSequenceNumber() == seq) continue;
                if (!Same()) return null;
                path = ReadPath(seq, pid);
                if (path != null) break;
            }
        }
        finally
        {
            if (selected != original && Same()) box.Write(selected, original, focused);
        }
        if (path == null || !live() || !focused()) return null;
        FileStream? opened;
        try { opened = OpenLocal(path); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException) { return null; }
        using var stream = opened;
        if (stream == null || !live() || !focused()) return null;
        var detail = DraftPhoto.Match(stream, tile.Data);
        return live() && focused() ? detail : null;
    }
}
