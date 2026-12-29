using System.Runtime.InteropServices;
using System.Windows.Media.Imaging;

namespace InputLink;

// Temporary plain text, image or CF_HDROP for one paste into a verified editor. Never serialize
// clipboard contents, invoke an arbitrary key sequence, or overwrite a newer copy.
internal static class ClipboardFile
{
    private const uint Drop = 15, UnicodeText = 13;
    private const int MaxBackup = 16 * 1024 * 1024;
    [DllImport("user32.dll")] private static extern bool OpenClipboard(nint owner);
    [DllImport("user32.dll")] private static extern bool CloseClipboard();
    [DllImport("user32.dll")] private static extern bool EmptyClipboard();
    [DllImport("user32.dll")] private static extern int CountClipboardFormats();
    [DllImport("user32.dll")] private static extern uint GetClipboardSequenceNumber();
    [DllImport("user32.dll")] private static extern nint GetClipboardOwner();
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
        uint[] formats = [Drop, UnicodeText, 8 /* DIB */, RegisterClipboardFormat("PNG"),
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

    // Closing after supplying CF_DIB may synthesize additional formats and
    // advance the sequence number. Only our specific, still-owned write may
    // adopt that number. Never inspect data from a replacement clipboard.
    private static bool OwnWrite(nint owner, uint tag, byte[] marker)
    {
        if (GetClipboardOwner() != owner || !IsClipboardFormatAvailable(tag)) return false;
        var block = GetClipboardData(tag);
        if (block == 0 || GlobalSize(block) < (nuint)marker.Length) return false;
        var p = GlobalLock(block);
        if (p == 0) return false;
        try
        {
            for (int i = 0; i < marker.Length; i++)
                if (Marshal.ReadByte(p, i) != marker[i]) return false;
            return true;
        }
        finally { GlobalUnlock(block); }
    }

    // CF_UNICODETEXT is terminated by a single NUL and uses CRLF on the clipboard.
    // Do not provide rich text, files or simulated Return/Tab keystrokes.
    internal static byte[]? TextPayload(string text)
    {
        if (text.Length == 0 || !text.Fits() ||
            text.Any(c => char.IsControl(c) && c is not ('\n' or '\t'))) return null;
        var windows = text.Replace("\n", "\r\n");
        var bytes = new byte[2 * (windows.Length + 1)];
        Encoding.Unicode.GetBytes(windows, bytes);
        return bytes;
    }

    internal static bool TryPasteText(nint owner, string text, Func<bool> focused)
    {
        if (!focused() || TextPayload(text) is not { } payload) return false;
        try { return Paste(owner, focused, UnicodeText, payload); }
        finally { Array.Clear(payload); }
    }

    internal static bool TryPaste(nint owner, string path, Func<bool> focused)
    {
        if (!Path.IsPathFullyQualified(path) || !File.Exists(path) || !focused()) return false;
        // DROPFILES followed by a double-NUL-terminated UTF-16 file list.
        byte[] drop = new byte[20 + 2 * (path.Length + 2)];
        drop[0] = 20;
        drop[16] = 1;
        Encoding.Unicode.GetBytes(path, drop.AsSpan(20));
        return Paste(owner, focused, Drop, drop);
    }

    // Null means no clipboard operation was attempted. A failed paste must
    // never be retried as a file: Ctrl+V can be consumed asynchronously.
    internal static bool? TryPasteImage(nint owner, byte[] data, Func<bool> focused,
        Action<BitmapSource>? capture = null, string? marker = null, Action<string>? encoded = null)
    {
        if (!focused()) return false;
        uint format = RegisterClipboardFormat("PNG");
        if (format == 0) return null;
        byte[]? dib = null;
        var png = ClipboardImage.Encode(data, pixels =>
        {
            capture?.Invoke(pixels);
            dib = ClipboardImage.Dib(pixels);
        });
        if (png == null || dib == null) return null;
        try
        {
            if (marker != null && png.Length <= ReceivedFile.Max - 32)
            {
                var marked = PngMarker.Add(png, marker);
                Array.Clear(png);
                png = marked;
                if (PngMarker.Read(png) == marker && PinnedSource.KeyForPng(png) is { } key) encoded?.Invoke(key);
            }
            return focused() && Paste(owner, focused, format, png, dib);
        }
        finally { Array.Clear(png); Array.Clear(dib); }
    }

    private static bool Paste(nint owner, Func<bool> focused, uint format, byte[] payload, byte[]? dib = null)
    {
        uint exclude = RegisterClipboardFormat("ExcludeClipboardContentFromMonitorProcessing");
        uint tag = RegisterClipboardFormat("InputLink.Paste");
        var marker = Guid.NewGuid().ToByteArray();
        if (tag == 0 || exclude == 0 || !Open(owner)) return false;
        var saved = new Dictionary<uint, byte[]>();
        uint sequence = 0;
        try
        {
            try
            {
                if (!Backup(saved) || !EmptyClipboard()) return false;
                if (!Put(exclude, new byte[4]) || !Put(tag, marker) ||
                    !Put(format, payload) || dib != null && !Put(8, dib))
                {
                    Restore(saved, exclude);
                    return false;
                }
                sequence = GetClipboardSequenceNumber();
                if (sequence == 0) { Restore(saved, exclude); return false; }
            }
            finally { CloseClipboard(); }
            if (GetClipboardSequenceNumber() != sequence)
            {
                if (!Open(owner)) return false;
                try
                {
                    if (!OwnWrite(owner, tag, marker)) return false;
                    sequence = GetClipboardSequenceNumber();
                }
                finally { CloseClipboard(); }
            }
            if (!NativeEdit.PasteClipboard(() => focused() && GetClipboardSequenceNumber() == sequence)) return false;
            // The target consumes Ctrl+V asynchronously. This runs on the receiver worker.
            Thread.Sleep(700);
            return true;
        }
        finally
        {
            if (sequence != 0 && Open(owner))
            {
                try { if (OwnWrite(owner, tag, marker)) Restore(saved, exclude); }
                finally { CloseClipboard(); }
            }
            foreach (var data in saved.Values) Array.Clear(data);
        }
    }
}
