using Accessibility;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Windows;
using static System.Buffers.Binary.BinaryPrimitives;
using Point = System.Drawing.Point;

namespace InputLink;

// One already verified, visible composer image. No URI resolution, navigation
// to neighbouring controls, or lookup in the clipboard or file system.
internal sealed class PinnedSource
{
    private const int MaxUrl = 10_000;
    private const string Png = "data:image/png;base64,";
    private const string Alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    internal string Key { get; }
    internal string? Marker { get; }
    internal byte[]? Complete { get; }

    private PinnedSource(string key, string? marker, byte[]? complete) =>
        (Key, Marker, Complete) = (key, marker, complete);
    public override string ToString() => nameof(PinnedSource);

    private static string Digest(ReadOnlySpan<byte> bytes) =>
        Convert.ToHexStringLower(SHA256.HashData(bytes));

    private static bool PngHeader(ReadOnlySpan<byte> bytes) =>
        bytes.Length >= 33 && bytes.StartsWith(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82 }) &&
        ReadInt32BigEndian(bytes[16..]) > 0 && ReadInt32BigEndian(bytes[20..]) > 0;

    private static bool PngEnd(ReadOnlySpan<byte> bytes) =>
        bytes.EndsWith(new byte[] { 0, 0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130 });

    // Chromium's exposed src can end partway through a Base64 quartet. Keep
    // every observed character in the prefix digest, including that fragment.
    internal static string? KeyForPng(ReadOnlySpan<byte> bytes)
    {
        if (!PngHeader(bytes) || !PngEnd(bytes)) return null;
        return EncodedKey(Png, bytes);
    }

    internal static string? KeyForFile(ReadOnlySpan<byte> bytes) =>
        bytes.StartsWith(new byte[] { 255, 216, 255 }) && bytes.EndsWith(new byte[] { 255, 217 })
            ? EncodedKey("data:image/jpeg;base64,", bytes) : KeyForPng(bytes);

    private static string EncodedKey(string header, ReadOnlySpan<byte> bytes)
    {
        int chars = MaxUrl - header.Length;
        if (bytes.Length <= chars / 4 * 3) return Digest(bytes);
        var encoded = Convert.ToBase64String(bytes[..Math.Min(bytes.Length, (chars + 3) / 4 * 3)]);
        return Digest(Encoding.UTF8.GetBytes(header + encoded[..chars]));
    }

    internal static PinnedSource? Parse(string url)
    {
        if (string.IsNullOrEmpty(url) || url.Length > MaxUrl ||
            !url.StartsWith("data:image/", StringComparison.OrdinalIgnoreCase)) return null;
        int comma = url.IndexOf(',');
        if (comma is < 20 or > 30 || !url.AsSpan(0, comma).EndsWith(";base64", StringComparison.OrdinalIgnoreCase))
            return null;
        string format = url[11..(comma - 7)].ToLowerInvariant();
        if (format is not ("png" or "jpeg" or "jpg" or "webp" or "gif")) return null;
        var payload = url.AsSpan(comma + 1);
        bool prefix = url.Length == MaxUrl;
        if (prefix)
        {
            if (payload.ContainsAnyExcept(Alphabet)) return null;
            payload = payload[..(payload.Length / 4 * 4)];
        }
        if (payload.Length < 20 || payload.Length % 4 != 0) return null;
        byte[] bytes = new byte[payload.Length / 4 * 3];
        if (!Convert.TryFromBase64Chars(payload, bytes, out int count)) return null;
        Array.Resize(ref bytes, count);
        if (!payload.SequenceEqual(Convert.ToBase64String(bytes))) return null;
        var data = bytes.AsSpan();
        bool valid = format switch
        {
            "png" => PngHeader(data) && (prefix || PngEnd(data)),
            "jpeg" or "jpg" => data.StartsWith(new byte[] { 255, 216, 255 }) &&
                (prefix || data.EndsWith(new byte[] { 255, 217 })),
            "gif" => (data.StartsWith("GIF87a"u8) || data.StartsWith("GIF89a"u8)) &&
                (prefix || data[^1] == 0x3b),
            "webp" => data.Length >= 20 && data.StartsWith("RIFF"u8) && data[8..12].SequenceEqual("WEBP"u8) &&
                (prefix ? ReadUInt32LittleEndian(data[4..]) > count - 8 : ReadUInt32LittleEndian(data[4..]) == count - 8),
            _ => false
        };
        if (!valid) return null;
        string? marker = format == "png" ? PngMarker.Read(data) : null;
        return prefix ? new(Digest(Encoding.UTF8.GetBytes(url)), marker, null) : new(Digest(data), marker, bytes);
    }

    // IA2 uses backslash escaping, including for the semicolon inside a data
    // URL. An escaped delimiter inside another property cannot introduce src.
    internal static PinnedSource? FromAttributes(string? attributes)
    {
        if (string.IsNullOrEmpty(attributes) || attributes.Length > 65_536) return null;
        string? source = null;
        int start = 0;
        for (int i = 0; i < attributes.Length; i++)
        {
            if (attributes[i] == '\\') { i++; continue; }
            if (attributes[i] != ';') continue;
            var pair = attributes.AsSpan(start, i - start);
            start = i + 1;
            if (!pair.StartsWith("src:", StringComparison.Ordinal)) continue;
            if (source != null || pair.Length > 4 + 2 * MaxUrl) return null;
            var value = new StringBuilder(pair.Length - 4);
            for (int j = 4; j < pair.Length; j++)
            {
                if (pair[j] == '\\' && (++j == pair.Length || !":;,=\\".Contains(pair[j]))) return null;
                value.Append(pair[j]);
            }
            source = value.ToString();
        }
        return start == attributes.Length && source != null ? Parse(source) : null;
    }

    [DllImport("user32.dll")] private static extern nint GetForegroundWindow();
    [DllImport("user32.dll")] private static extern nint WindowFromPoint(Point point);
    [DllImport("user32.dll")] private static extern nint GetAncestor(nint window, uint flags);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(nint window, out int pid);
    [DllImport("oleacc.dll")] private static extern int AccessibleObjectFromPoint(Point point,
        [MarshalAs(UnmanagedType.Interface)] out IAccessible image, [MarshalAs(UnmanagedType.Struct)] out object child);

    [ComImport, Guid("6D5140C1-7436-11CE-8034-00AA006009FA"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface Service
    {
        [PreserveSig] int QueryService(ref Guid service, ref Guid iid, out nint pointer);
    }

    [ComImport, Guid("E89F726E-C4F4-4c19-BB19-B647D7FA8478"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IA2
    {
        // IDispatch, IAccessible and the preceding IAccessible2 slots. The
        // only member called on this interface is get_attributes, slot 45.
        void U3(); void U4(); void U5(); void U6(); void U7(); void U8(); void U9();
        void U10(); void U11(); void U12(); void U13(); void U14(); void U15(); void U16();
        void U17(); void U18(); void U19(); void U20(); void U21(); void U22(); void U23();
        void U24(); void U25(); void U26(); void U27(); void U28(); void U29(); void U30();
        void U31(); void U32(); void U33(); void U34(); void U35(); void U36(); void U37();
        void U38(); void U39(); void U40(); void U41(); void U42(); void U43(); void U44();
        [PreserveSig] int GetAttributes([MarshalAs(UnmanagedType.BStr)] out string? attributes);
    }

    internal static bool Fits(Rect bounds, int role, int x, int y, int width, int height) =>
        role == 40 && width is >= 32 and <= 384 && height is >= 32 and <= 384 &&
        Math.Abs(x - bounds.Left) <= 5 && Math.Abs(y - bounds.Top) <= 5 &&
        Math.Abs((double)x + width - bounds.Right) <= 5 && Math.Abs((double)y + height - bounds.Bottom) <= 5;

    internal static PinnedSource? Read(nint window, int pid, Rect bounds, Func<bool> live)
    {
        if (window == 0 || pid <= 0 || bounds.IsEmpty || !(bounds.Width is >= 28 and <= 384 &&
            bounds.Height is >= 28 and <= 384 && Math.Abs(bounds.X) < 1_000_000 &&
            Math.Abs(bounds.Y) < 1_000_000)) return null;
        var center = new Point((int)(bounds.X + bounds.Width / 2), (int)(bounds.Y + bounds.Height / 2));
        bool Current()
        {
            if (!live() || GetForegroundWindow() != window ||
                GetWindowThreadProcessId(window, out int owner) == 0 || owner != pid) return false;
            var hit = WindowFromPoint(center);
            return hit != 0 && GetAncestor(hit, 2) == window &&
                GetWindowThreadProcessId(hit, out int process) != 0 && process == pid;
        }
        try
        {
            if (!Current() || AccessibleObjectFromPoint(center, out var image, out var id) != 0 ||
                id is not 0 || image is not Service service) return null;
            bool SameImage()
            {
                if (!Current() || image.get_accRole(0) is not 40) return false;
                image.accLocation(out int x, out int y, out int w, out int h, 0);
                return Fits(bounds, 40, x, y, w, h) && Current();
            }
            if (!SameImage()) return null;
            var iid = typeof(IA2).GUID;
            foreach (var guid in new[] { typeof(IAccessible).GUID, iid })
            {
                var requested = guid;
                int hr = service.QueryService(ref requested, ref iid, out nint pointer);
                if (pointer == 0) continue;
                try
                {
                    if (hr != 0) continue;
                    if (Marshal.GetObjectForIUnknown(pointer) is not IA2 source || !SameImage() ||
                        source.GetAttributes(out var attrs) != 0 || !SameImage()) return null;
                    var result = FromAttributes(attrs);
                    return Current() ? result : null;
                }
                finally { Marshal.Release(pointer); }
            }
        }
        catch (Exception ex) when (ex is InvalidCastException or InvalidComObjectException or
            InvalidOperationException or ArgumentException or ExternalException or NotSupportedException or
            DllNotFoundException or EntryPointNotFoundException or OperationCanceledException) { }
        return null;
    }
}
