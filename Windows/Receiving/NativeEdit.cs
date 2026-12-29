using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace InputLink;

// Only system edit messages below WM_USER are marshalled by Windows across processes.
// SendMessageTimeout also keeps a stalled editor from tying up the receiving worker.
internal static partial class NativeEdit
{
    private const uint WM_GETTEXT = 0xD, WM_GETTEXTLENGTH = 0xE, EM_GETSEL = 0xB0,
        EM_SETSEL = 0xB1, EM_SCROLLCARET = 0xB7, EM_REPLACESEL = 0xC2, EM_GETPASSWORDCHAR = 0xD2;
    private const uint Flags = 0x2 | 0x20; // SMTO_ABORTIFHUNG | SMTO_ERRORONEXIT
    private const uint Timeout = 180;
    private const int ES_MULTILINE = 4, ES_PASSWORD = 0x20, ES_READONLY = 0x800, ES_NUMBER = 0x2000;

    [StructLayout(LayoutKind.Sequential)]
    private struct GuiThreadInfo
    {
        public int Size, Flags;
        public nint Active, Focus, Capture, MenuOwner, MoveSize, Caret;
        public int Left, Top, Right, Bottom;
    }

    [DllImport("user32.dll")] private static extern nint GetForegroundWindow();
    [DllImport("user32.dll")] private static extern bool GetGUIThreadInfo(uint thread, ref GuiThreadInfo info);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(nint hwnd, out int pid);
    [DllImport("user32.dll")] private static extern nint GetAncestor(nint hwnd, uint flags);
    [DllImport("user32.dll")] private static extern bool IsWindowEnabled(nint hwnd);
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(nint hwnd);
    [DllImport("user32.dll")] private static extern bool IsWindowUnicode(nint hwnd);
    [DllImport("user32.dll")] private static extern int GetWindowLongW(nint hwnd, int index);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern int GetClassName(nint hwnd, StringBuilder name, int count);
    [DllImport("user32.dll")] private static extern nint SendMessageTimeoutW(nint hwnd, uint msg, nint w, nint l, uint flags, uint timeout, out nint result);
    [DllImport("user32.dll", EntryPoint = "SendMessageTimeoutW", ExactSpelling = true, CharSet = CharSet.Unicode)]
    private static extern nint Read(nint hwnd, uint msg, nint w, StringBuilder text, uint flags, uint timeout, out nint result);
    [DllImport("user32.dll", EntryPoint = "SendMessageTimeoutW", ExactSpelling = true, CharSet = CharSet.Unicode)]
    private static extern nint Write(nint hwnd, uint msg, nint w, string text, uint flags, uint timeout, out nint result);
    [DllImport("user32.dll", EntryPoint = "SendMessageTimeoutW", ExactSpelling = true)]
    private static extern nint Selection(nint hwnd, uint msg, out int start, out int end, uint flags, uint timeout, out nint result);
    [DllImport("kernel32.dll")] private static extern SafeProcessHandle OpenProcess(uint access, bool inherit, int pid);
    [DllImport("advapi32.dll")] private static extern bool OpenProcessToken(SafeProcessHandle process, uint access, out SafeAccessTokenHandle token);
    [DllImport("advapi32.dll")] private static extern bool GetTokenInformation(SafeAccessTokenHandle token, int info, out int value, int length, out int size);

    internal static bool StandardUser(int pid)
    {
        // PROCESS_QUERY_LIMITED_INFORMATION, TOKEN_QUERY, TokenElevation.
        using var process = OpenProcess(0x1000, false, pid);
        if (process.IsInvalid || !OpenProcessToken(process, 8, out var token)) return false;
        using (token)
            return GetTokenInformation(token, 20, out int elevated, sizeof(int), out _) && elevated == 0;
    }

    internal readonly record struct Window(nint Foreground, nint Handle, int Pid);
    internal static Window? Foreground(bool allowShell = false)
    {
        var active = GetForegroundWindow();
        var ui = new GuiThreadInfo { Size = Marshal.SizeOf<GuiThreadInfo>() };
        if (active == 0 || !GetGUIThreadInfo(0, ref ui) || active != ui.Active ||
            ui.MenuOwner != 0 || ui.MoveSize != 0) return null;
        // A desktop background need not have a child keyboard focus window.
        // It can be a shortcut target only. Never substitute it for an editor.
        if (allowShell && ui.Focus == 0 && Class(active) is "Progman" or "WorkerW") ui.Focus = active;
        if (ui.Focus == 0 || GetAncestor(ui.Focus, 2) != active ||
            !IsWindowEnabled(ui.Focus) || !IsWindowVisible(ui.Focus)) return null;
        if (GetWindowThreadProcessId(ui.Focus, out var pid) == 0 || pid == Environment.ProcessId ||
            GetWindowThreadProcessId(active, out var owner) == 0 || owner != pid) return null;
        return new Window(active, ui.Focus, pid);
    }

    internal static string Class(nint hwnd)
    {
        var name = new StringBuilder(256);
        return GetClassName(hwnd, name, name.Capacity) == 0 ? "" : name.ToString();
    }

    internal static bool Describe(nint hwnd, out string kind, out bool multiline)
    {
        int style = GetWindowLongW(hwnd, -16);
        multiline = (style & ES_MULTILINE) != 0;
        kind = (style & ES_NUMBER) != 0 ? "number" : "text";
        if (!IsWindowUnicode(hwnd) || style == 0 || (style & ES_READONLY) != 0) return false;
        if ((style & ES_PASSWORD) != 0) kind = "password";
        else
        {
            if (SendMessageTimeoutW(hwnd, EM_GETPASSWORDCHAR, 0, 0, Flags, Timeout, out var mask) == 0)
                return false;
            if (mask != 0) kind = "password";
        }
        if (kind == "password") multiline = false;
        return true;
    }

    internal static TextSnapshot? Snapshot(nint hwnd, bool rich)
    {
        if (!Describe(hwnd, out var kind, out _) || kind is "password" or "pin" ||
            SendMessageTimeoutW(hwnd, WM_GETTEXTLENGTH, 0, 0, Flags, Timeout, out var length) == 0 ||
            length < 0 || length > Fields.MaxBytes) return null;
        var text = new StringBuilder((int)length + 1);
        if (Read(hwnd, WM_GETTEXT, text.Capacity, text, Flags, Timeout, out var copied) == 0 ||
            copied != length || copied != text.Length ||
            Selection(hwnd, EM_GETSEL, out int start, out int end, Flags, Timeout, out _) == 0)
            return null;
        var raw = text.ToString();
        // Rich Edit 2+ uses one internal CR per paragraph, even when WM_GETTEXT returns CRLF.
        if (!rich)
        {
            if (start < 0 || end < start || end > raw.Length) return null;
            start -= raw.AsSpan(0, start).Count("\r\n");
            end -= raw.AsSpan(0, end).Count("\r\n");
        }
        var normalized = FocusEditor.Normalize(raw);
        // A backwards selection across several paragraphs can include Rich Edit's
        // implicit final paragraph marker. It isn't part of WM_GETTEXT.
        if (rich && start <= normalized.Length && end == normalized.Length + 1) end--;
        if (start < 0 || end < start || end > normalized.Length) return null;
        return new TextSnapshot(normalized, start, end);
    }

    internal static bool Select(nint hwnd, bool rich, string text, int anchor, int head)
    {
        if (!rich)
        {
            anchor += text.AsSpan(0, anchor).Count('\n');
            head += text.AsSpan(0, head).Count('\n');
        }
        return SendMessageTimeoutW(hwnd, EM_SETSEL, anchor, head, Flags, Timeout, out _) != 0;
    }

    internal static void Scroll(nint hwnd) =>
        SendMessageTimeoutW(hwnd, EM_SCROLLCARET, 0, 0, Flags, Timeout, out _);

    internal static bool Replace(nint hwnd, string text) =>
        Write(hwnd, EM_REPLACESEL, 1, text.Replace("\n", "\r\n"), Flags, Timeout, out _) != 0;

    // Windows x64 INPUT. Keyboard and mouse share the native union, but
    // each adapter constructs its own events after separate validation.
    [StructLayout(LayoutKind.Explicit, Size = 40)]
    internal struct Input
    {
        [FieldOffset(0)] public uint Type;
        [FieldOffset(8)] public ushort Key;
        [FieldOffset(10)] public ushort Unit;
        [FieldOffset(12)] public uint Flags;
        [FieldOffset(8)] public int MouseX;
        [FieldOffset(12)] public int MouseY;
        [FieldOffset(16)] public int MouseData;
        [FieldOffset(20)] public uint MouseFlags;
    }

    [DllImport("user32.dll")] private static extern uint SendInput(uint count, Input[] input, int size);
    [DllImport("user32.dll")] private static extern short GetAsyncKeyState(int key);
    private static bool Down(int key) => GetAsyncKeyState(key) < 0;
    private static bool ModifiersFree(Func<int, bool> down) =>
        !down(0x10) && !down(0x11) && !down(0x12) && !down(0x5B) && !down(0x5C);
    private static uint Insert(Input[] input) => SendInput((uint)input.Length, input, Marshal.SizeOf<Input>());
    private static bool Send(Input[] input, Func<bool> focused) =>
        IntPtr.Size == 8 && focused() && ModifiersFree(Down) && Insert(input) == input.Length;

    internal static bool Type(string text, Func<bool> focused)
    {
        if (text.Any(char.IsControl)) return false;
        for (var offset = 0; offset < text.Length;)
        {
            var count = Math.Min(256, text.Length - offset);
            if (char.IsHighSurrogate(text[offset + count - 1])) count--;
            if (count == 0) return false;
            var inputs = new Input[count * 2];
            for (var i = 0; i < count; i++)
            {
                inputs[2 * i] = new Input { Type = 1, Unit = text[offset + i], Flags = 4 };
                inputs[2 * i + 1] = new Input { Type = 1, Unit = text[offset + i], Flags = 6 };
            }
            if (!Send(inputs, focused)) return false;
            offset += count;
        }
        return true;
    }

    // Only the local attachment adapter may request this fixed shortcut.
    internal static bool CopyPicture(Func<bool> focused) => Send([
        new Input { Type = 1, Key = 0x11 }, new Input { Type = 1, Key = 0x43 },
        new Input { Type = 1, Key = 0x43, Flags = 2 }, new Input { Type = 1, Key = 0x11, Flags = 2 }
    ], focused);

    internal static bool PasteClipboard(Func<bool> focused) => Send([
        new Input { Type = 1, Key = 0x11 }, new Input { Type = 1, Key = 0x56 },
        new Input { Type = 1, Key = 0x56, Flags = 2 }, new Input { Type = 1, Key = 0x11, Flags = 2 }
    ], focused);

    internal static bool Navigate(string kind, int count, bool select, Func<bool> focused)
    {
        ushort key = kind switch {
            "backspace" => 8, "left" => 37, "up" => 38, "right" => 39, "down" => 40, _ => 0
        };
        if (key == 0 || (key == 8 ? select || count is < 1 or > 256 : count != 1)) return false;
        uint flags = key == 8 ? 0u : 1u;
        var inputs = new Input[count * 2 + (select ? 2 : 0)];
        if (select)
        {
            inputs[0] = new Input { Type = 1, Key = 16 };
            inputs[^1] = new Input { Type = 1, Key = 16, Flags = 2 };
        }
        for (int i = 0; i < count; i++)
        {
            var at = i * 2 + (select ? 1 : 0);
            inputs[at] = new Input { Type = 1, Key = key, Flags = flags };
            inputs[at + 1] = new Input { Type = 1, Key = key, Flags = flags | 2 };
        }
        return Send(inputs, focused);
    }
}
