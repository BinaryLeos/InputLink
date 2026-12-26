using System.Runtime.InteropServices;

namespace InputLink;

// Temporary CF_HDROP for one paste into the verified chat editor. Never serialize
// clipboard contents, invoke an arbitrary key sequence, or overwrite a newer copy.
internal static class ClipboardFile
{
    private const uint Drop = 15;
    private const int MaxBackup = 16 * 1024 * 1024;
    [DllImport("user32.dll")] private static extern bool OpenClipboard(nint owner);
    [DllImport("user32.dll")] private static extern bool CloseClipboard();
    [DllImport("user32.dll")] private static extern bool EmptyClipboard();
    [DllImport("user32.dll")] private static extern int CountClipboardFormats();
    [DllImport("user32.dll")] private static extern uint GetClipboardSequenceNumber();
    [DllImport("user32.dll")] private static extern bool IsClipboardFormatAvailable(uint format);
    [DllImport("user32.dll")] private static extern nint GetClipboardData(uint format);
    [DllImport("user32.dll")] private static extern nint SetClipboardData(uint format, nint handle);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern uint RegisterClipboardFormat(string name);
    [DllImport("kernel32.dll")] private static extern nint GlobalAlloc(uint flags, nuint size);
    [DllImport("kernel32.dll")] private static extern nuint GlobalSize(nint handle);
    [DllImport("kernel32.dll")] private static extern nint GlobalLock(nint handle);
    [DllImport("kernel32.dll")] private static extern bool GlobalUnlock(nint handle);
    [DllImport("kernel32.dll")] private static extern nint GlobalFree(nint handle);

    private static bool Open(nint owner)
    {
        if (owner == 0) return false;
        for (int i = 0; i < 10; i++)
        {
            if (OpenClipboard(owner)) return true;
            Thread.Sleep(20);
        }
        return false;
    }

    private static bool Put(uint format, byte[] data)
    {
        if (format == 0) return false;
        var block = GlobalAlloc(0x42, (nuint)data.Length); // GMEM_MOVEABLE | GMEM_ZEROINIT
        if (block == 0) return false;
        try
        {
            var buffer = GlobalLock(block);
            if (buffer == 0) return false;
            try { Marshal.Copy(data, 0, buffer, data.Length); }
            finally { GlobalUnlock(block); }
            if (SetClipboardData(format, block) == 0) return false;
            block = 0; // now owned by Windows
            return true;
        }
        finally { if (block != 0) GlobalFree(block); }
    }

    private static bool Backup(Dictionary<uint, byte[]> saved)
    {
        if (CountClipboardFormats() == 0) return true;
        // Only copy known HGLOBAL formats as opaque bytes. No custom object deserialization.
        uint[] formats = [Drop, 13 /* Unicode */, 8 /* DIB */, RegisterClipboardFormat("PNG"),
            RegisterClipboardFormat("HTML Format"), RegisterClipboardFormat("Rich Text Format")];
        int remaining = MaxBackup;
        foreach (var format in formats)
        {
            if (format == 0 || !IsClipboardFormatAvailable(format)) continue;
            var block = GetClipboardData(format);
            if (block == 0) return false;
            var size = GlobalSize(block);
            if (size == 0 || size > (nuint)remaining) return false;
            var ptr = GlobalLock(block);
            if (ptr == 0) return false;
            try
            {
                var copy = new byte[(int)size];
                Marshal.Copy(ptr, copy, 0, copy.Length);
                saved.Add(format, copy);
                remaining -= copy.Length;
            }
            finally { GlobalUnlock(block); }
        }
        return saved.Count > 0;
    }

    private static void Restore(Dictionary<uint, byte[]> saved, uint exclude)
    {
        if (!EmptyClipboard() || saved.Count == 0) return;
        Put(exclude, new byte[4]);
        foreach (var entry in saved) Put(entry.Key, entry.Value);
    }

    internal static bool TryPaste(nint owner, string path, Func<bool> focused)
    {
        if (!Path.IsPathFullyQualified(path) || !File.Exists(path) || !focused()) return false;
        // DROPFILES followed by a double-NUL-terminated UTF-16 file list.
        byte[] drop = new byte[20 + 2 * (path.Length + 2)];
        drop[0] = 20;
        drop[16] = 1;
        Encoding.Unicode.GetBytes(path, drop.AsSpan(20));
        uint exclude = RegisterClipboardFormat("ExcludeClipboardContentFromMonitorProcessing");
        if (exclude == 0 || !Open(owner)) return false;
        var saved = new Dictionary<uint, byte[]>();
        uint sequence = 0;
        try
        {
            try
            {
                if (!Backup(saved) || !EmptyClipboard()) return false;
                if (!Put(exclude, new byte[4]) || !Put(Drop, drop))
                {
                    Restore(saved, exclude);
                    return false;
                }
                sequence = GetClipboardSequenceNumber();
                if (sequence == 0) { Restore(saved, exclude); return false; }
            }
            finally { CloseClipboard(); }
            if (!NativeEdit.PasteFile(() => focused() && GetClipboardSequenceNumber() == sequence)) return false;
            // The target consumes Ctrl+V asynchronously. This runs on the receiver worker.
            Thread.Sleep(700);
            return true;
        }
        finally
        {
            if (sequence != 0 && Open(owner))
            {
                try { if (GetClipboardSequenceNumber() == sequence) Restore(saved, exclude); }
                finally { CloseClipboard(); }
            }
            foreach (var data in saved.Values) Array.Clear(data);
        }
    }
}
