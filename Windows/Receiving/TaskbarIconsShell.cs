using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace InputLink;

internal static partial class NativeEdit
{
    [DllImport("user32.dll")] private static extern nint GetShellWindow();
    [DllImport("user32.dll")] private static extern bool DestroyIcon(nint icon);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern uint GetDriveTypeW(string root);
    [DllImport("shell32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern uint ExtractIconExW(string path, int index, out nint large, nint small, uint count);
    [DllImport("shell32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern int SHParseDisplayName(string path, nint context, out nint pidl, uint flags, nint attributes);
    [DllImport("shell32.dll", ExactSpelling = true)]
    private static extern nint SHGetFileInfoW(nint pidl, uint attributes, out ShellFileInfo info, int size, uint flags);
    [StructLayout(LayoutKind.Sequential, Size = 696)] // SHFILEINFOW on x64. Request just the HICON.
    private struct ShellFileInfo { public nint Icon; }

    internal static bool IsTaskbar(nint handle) =>
        Class(handle) is "Shell_TrayWnd" or "Shell_SecondaryTrayWnd" && IsWindowVisible(handle) &&
        GetWindowThreadProcessId(GetShellWindow(), out int shell) != 0 &&
        GetWindowThreadProcessId(handle, out int owner) != 0 && owner == shell;

    internal static bool TaskbarHit(nint bar, System.Drawing.Point point) =>
        GetAncestor(WindowFromPoint(point), 2) == bar;

    // A pinned desktop program can have only a local EXE path as its ID
    // and no running window or AppsFolder entry. Never launch the target.
    internal static byte[]? ExecutableIcon(string? path)
    {
        if (path == null || !MouseTaskbar.LocalExecutable(path) || GetDriveTypeW(path[..3]) != 3 ||
            ExtractIconExW(path, 0, out var icon, 0, 1) != 1 || icon == 0) return null;
        try { return MouseIcons.FromHandle(icon); }
        finally { DestroyIcon(icon); }
    }

    // AppsFolder includes pinned programs without a running window. The
    // shell API returns an icon, never the item's contents or a thumbnail.
    internal static byte[]? RegisteredIcon(string id)
    {
        const uint pidlFlag = 8, iconFlag = 0x100;
        if (SHParseDisplayName(@"shell:AppsFolder\" + id, 0, out nint pidl, 0, 0) != 0 || pidl == 0) return null;
        try
        {
            if (SHGetFileInfoW(pidl, 0, out var info, Marshal.SizeOf<ShellFileInfo>(), pidlFlag | iconFlag) == 0 ||
                info.Icon == 0) return null;
            try { return MouseIcons.FromHandle(info.Icon); }
            finally { DestroyIcon(info.Icon); }
        }
        finally { Marshal.FreeCoTaskMem(pidl); }
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern bool QueryFullProcessImageNameW(SafeProcessHandle process, int flags, StringBuilder path, ref int size);
    [DllImport("shell32.dll")] private static extern int SHGetPropertyStoreForWindow(
        nint window, ref Guid iid, out IPropertyStore store);
    [DllImport("ole32.dll")] private static extern int PropVariantClear(ref Variant value);
    [ComImport, Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPropertyStore
    {
        [PreserveSig] int GetCount(out int count);
        [PreserveSig] int GetAt(int index, out PropertyKey key);
        [PreserveSig] int GetValue(ref PropertyKey key, out Variant value);
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct PropertyKey { internal Guid Format; internal int Index; }
    [StructLayout(LayoutKind.Explicit, Size = 24)]
    private struct Variant
    {
        [FieldOffset(0)] internal ushort Type;
        [FieldOffset(8)] internal nint Pointer;
    }

    private static string? WindowAppId(nint hwnd)
    {
        var iid = typeof(IPropertyStore).GUID;
        if (SHGetPropertyStoreForWindow(hwnd, ref iid, out var store) != 0) return null;
        try
        {
            var key = new PropertyKey { Format = new("9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3"), Index = 5 };
            if (store.GetValue(ref key, out var value) != 0) return null;
            try { return value.Type == 31 ? Marshal.PtrToStringUni(value.Pointer) : null; }
            finally { PropVariantClear(ref value); }
        }
        finally { Marshal.ReleaseComObject(store); }
    }

    private static string? ProcessPath(int pid)
    {
        using var process = OpenProcess(0x1000, false, pid);
        if (process.IsInvalid) return null;
        int length = 512;
        var path = new StringBuilder(length);
        return QueryFullProcessImageNameW(process, 0, path, ref length) ? path.ToString() : null;
    }

    // Match unregistered button IDs to an explicit window AppID or the
    // exact executable path. Minimized windows can still have a button.
    internal static void MatchTaskbarIcons(HashSet<string> ids, Dictionary<string, byte[]> icons, Func<bool> live)
    {
        bool paths = ids.Any(MouseTaskbar.LocalExecutable);
        bool explicitIds = ids.Any(id => !MouseTaskbar.LocalExecutable(id));
        var programs = ids.Select(id => (Id: id, Name: MouseTaskbar.ProgramName(id)))
            .Where(pair => pair.Name != null).ToArray();
        var candidates = new Dictionary<string, (string Path, MouseIconSource Source)>(StringComparer.OrdinalIgnoreCase);
        var seen = new HashSet<nint>();
        for (nint h = GetTopWindow(0); h != 0 && ids.Count != 0; h = GetWindow(h, 2))
        {
            if (!live() || seen.Count >= 2048 || !seen.Add(h)) return;
            if (!IsWindowVisible(h) || (GetWindowLongW(h, -20) & 0x80) != 0 ||
                GetWindowDisplayAffinity(h, out uint affinity) && affinity != 0) continue;
            var source = IconSource(h);
            if (source.Handle == 0) continue;
            string? id = explicitIds ? WindowAppId(h) : null;
            if ((paths || programs.Length > 0) && (id == null || !ids.Contains(id)))
            {
                var path = ProcessPath(source.Process);
                if (string.IsNullOrEmpty(id) && path != null && programs.Length > 0)
                {
                    string name = Path.GetFileNameWithoutExtension(path);
                    foreach (var app in programs)
                    {
                        if (!name.Equals(app.Name, StringComparison.OrdinalIgnoreCase)) continue;
                        if (!candidates.TryGetValue(app.Id, out var prior)) candidates[app.Id] = (path, source);
                        else if (!path.Equals(prior.Path, StringComparison.OrdinalIgnoreCase))
                            candidates[app.Id] = ("", default);
                    }
                }
                id = path;
            }
            if (id == null || !ids.Contains(id) || !live()) continue;
            if (MouseIcons.FromWindow(h) is { } pixels && IconSource(h) == source)
            {
                icons[id] = pixels;
                ids.Remove(id);
            }
        }
        foreach (var (id, candidate) in candidates)
        {
            var source = candidate.Source;
            if (!live()) return;
            if (source.Handle != 0 && ids.Contains(id) && IconSource(source.Handle) == source &&
                MouseIcons.FromWindow(source.Handle) is { } pixels && IconSource(source.Handle) == source)
                icons[id] = pixels;
        }
    }
}
