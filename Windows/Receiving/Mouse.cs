using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;

namespace InputLink;

// A menu, window drag or focus change between two buttons is still part
// of the same mouse gesture. Never substitute this identity for an editor.
internal readonly record struct MouseTarget(nint Window, int Pid, int Generation);

internal static partial class NativeEdit
{
    internal const uint Move = 0x0001, LeftDown = 0x0002, LeftUp = 0x0004,
        RightDown = 0x0008, RightUp = 0x0010, Wheel = 0x0800;
    [DllImport("user32.dll")] private static extern bool GetCursorPos(out System.Drawing.Point point);
    [DllImport("user32.dll")] private static extern nint WindowFromPoint(System.Drawing.Point point);

    private static bool MouseWindow(nint window, int pid)
    {
        try
        {
            if (!IsWindowVisible(window) || !StandardUser(pid)) return false;
            using var process = Process.GetProcessById(pid);
            return ShortcutFocus.InteractiveWindow(new Window(window, window, pid), process);
        }
        catch (Exception e) when (e is InvalidOperationException or ArgumentException or Win32Exception
            or UnauthorizedAccessException or NotSupportedException) { return false; }
    }

    // The receiver itself can be foreground immediately after pairing.
    // Permit moving away from it, without giving control of its settings.
    internal static MouseTarget? ProbeMouse(nint owner, int generation)
    {
        nint active = GetForegroundWindow();
        if (active == 0 || GetWindowThreadProcessId(active, out int pid) == 0 ||
            pid == Environment.ProcessId && active != owner || !MouseWindow(active, pid) ||
            active != GetForegroundWindow()) return null;
        return new MouseTarget(active, pid, generation);
    }

    internal static bool MouseCurrent(MouseTarget target, int generation) =>
        target.Generation == generation && GetForegroundWindow() == target.Window &&
        GetWindowThreadProcessId(target.Window, out int pid) != 0 && pid == target.Pid;

    // A click can land in a different process than the foreground window.
    private static bool CanPoint()
    {
        if (!GetCursorPos(out var point)) return false;
        var hit = WindowFromPoint(point);
        return hit != 0 && GetWindowThreadProcessId(hit, out int pid) != 0 &&
            pid != Environment.ProcessId && MouseWindow(hit, pid) &&
            GetCursorPos(out var latest) && WindowFromPoint(latest) == hit;
    }

    internal static bool SendMouse(Input input) => IntPtr.Size == 8 && Insert([input]) == 1;

    internal static bool MouseAllowed(Input input) => MouseAllowed(input, Down, CanPoint);

    internal static bool MouseAllowed(Input input, Func<int, bool> down, Func<bool> canPoint) =>
        input.MouseFlags switch
        {
            Move or LeftUp or RightUp => true, // Move or unwind our own buttons.
            LeftDown => canPoint() && !down(1) && ModifiersFree(down),
            RightDown => canPoint() && !down(2) && ModifiersFree(down),
            Wheel => canPoint() && ModifiersFree(down),
            _ => false
        };
}
