using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Windows.Automation;

namespace InputLink;

// Contains only local identities, never window titles, values or selections.
// A different button in the same UIA host changes the runtime ID.
internal sealed record ShortcutFocus(NativeEdit.Window Window, string RuntimeId, int Generation)
{
    [DllImport("user32.dll")] private static extern bool IsHungAppWindow(nint hwnd);
    [DllImport("user32.dll")] private static extern nint OpenInputDesktop(uint flags, bool inherit, uint access);
    [DllImport("user32.dll")] private static extern bool CloseDesktop(nint handle);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool GetUserObjectInformationW(nint obj, int index, StringBuilder name, int size, out int needed);
    [DllImport("wtsapi32.dll")]
    private static extern bool WTSQuerySessionInformationW(nint server, int session, int info, out nint value, out int bytes);
    [DllImport("wtsapi32.dll")] private static extern void WTSFreeMemory(nint memory);

    internal static bool? RdpSession()
    {
        const int clientProtocolType = 16;
        if (!WTSQuerySessionInformationW(0, -1, clientProtocolType, out var ptr, out int bytes)) return null;
        try { return ptr != 0 && bytes >= sizeof(short) ? Marshal.ReadInt16(ptr) == 2 : null; }
        finally { WTSFreeMemory(ptr); }
    }

    // WTSINFOEXW starts with a DWORD and an 8-byte-aligned union on win-x64.
    // Read only the prefix of WTSINFOEX_LEVEL1_W, not the user or domain.
    [StructLayout(LayoutKind.Explicit, Size = 20)]
    private struct SessionHeader
    {
        [FieldOffset(0)] public int Level;
        [FieldOffset(8)] public int Session;
        [FieldOffset(12)] public int State;
        [FieldOffset(16)] public int Flags;
    }

    internal static bool Interactive(int level, int session, int own, int state, int flags) =>
        level == 1 && session == own && own > 0 && state == 0 && flags == 1; // WTSActive, WTS_SESSIONSTATE_UNLOCK

    internal static bool Unlocked(int session)
    {
        const int sessionInfoEx = 25, desktopReadObjects = 1, objectName = 2;
        if (!Environment.Is64BitProcess || !WTSQuerySessionInformationW(0, -1, sessionInfoEx, out var ptr, out int bytes))
            return false;
        try
        {
            if (ptr == 0 || bytes < Marshal.SizeOf<SessionHeader>()) return false;
            var info = Marshal.PtrToStructure<SessionHeader>(ptr);
            if (!Interactive(info.Level, info.Session, session, info.State, info.Flags)) return false;
        }
        finally { WTSFreeMemory(ptr); }

        // WTS can still report an unlocked session during a secure desktop prompt.
        nint desktop = OpenInputDesktop(0, false, desktopReadObjects);
        if (desktop == 0) return false;
        try
        {
            var name = new StringBuilder(64);
            return GetUserObjectInformationW(desktop, objectName, name, name.Capacity * 2, out _) &&
                string.Equals(name.ToString(), "Default", StringComparison.OrdinalIgnoreCase);
        }
        finally { CloseDesktop(desktop); }
    }

    internal static bool AllowedProcess(string process) => process.ToLowerInvariant() is not
        ("" or "credentialuibroker" or "consent" or "logonui" or "winlogon" or "lockapp" or "lsass"
        or "windowssecurity" or "securityhealthhost" or "credentialui" or "useraccountcontrolsettings"
        or "windowsterminal" or "conhost" or "openconsole");

    // The password editor has its own identity check. It shares the desktop,
    // session and responsiveness checks but can never be a shortcut target.
    internal static bool InteractiveWindow(NativeEdit.Window win, Process process)
    {
        using var own = Process.GetCurrentProcess();
        int session = own.SessionId;
        return !IsHungAppWindow(win.Foreground) && !IsHungAppWindow(win.Handle) &&
            session == process.SessionId && Unlocked(session) && AllowedProcess(process.ProcessName);
    }

    internal static ShortcutFocus? Probe(int generation)
    {
        try
        {
            if (NativeEdit.Foreground(allowShell: true) is not { } win ||
                !NativeEdit.StandardUser(win.Pid)) return null;
            using var process = Process.GetProcessById(win.Pid);
            if (!InteractiveWindow(win, process)) return null;
            string app = process.ProcessName;
            var cls = NativeEdit.Class(win.Handle);
            if (cls.Length == 0) return null;
            string id = cls;
            if (!(win.Handle == win.Foreground && cls is "Progman" or "WorkerW" &&
                app.Equals("explorer", StringComparison.OrdinalIgnoreCase)))
            {
                var box = AutomationElement.FocusedElement;
                if (box == null || box.Current.ProcessId != win.Pid || !box.Current.HasKeyboardFocus ||
                    !box.Current.IsEnabled || box.Current.IsPassword || box.GetRuntimeId() is not { Length: > 0 } rid)
                    return null;
                id += "/" + string.Join('.', rid);
                // Native controls may mask their text dynamically without ES_PASSWORD.
                if ((cls.Equals("edit", StringComparison.OrdinalIgnoreCase) ||
                    cls.StartsWith("richedit", StringComparison.OrdinalIgnoreCase) ||
                    cls.StartsWith("windowsforms10.edit.", StringComparison.OrdinalIgnoreCase) ||
                    cls.StartsWith("windowsforms10.richedit", StringComparison.OrdinalIgnoreCase)) &&
                    (!NativeEdit.Describe(win.Handle, out var kind, out _) || kind is "password" or "pin"))
                    return null;
            }
            return NativeEdit.Foreground(allowShell: true) == win ? new(win, id, generation) : null;
        }
        catch (Exception e) when (e is InvalidOperationException or ArgumentException or Win32Exception
            or ElementNotAvailableException or ElementNotEnabledException or COMException
            or UnauthorizedAccessException or NotSupportedException or TimeoutException)
        { return null; }
    }
}
