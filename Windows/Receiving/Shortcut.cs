namespace InputLink;

// Only named keys enter this adapter. A printable US key always needs at
// least one explicit modifier. Uppercase letter names do not imply Shift.
internal sealed class Shortcut
{
    internal ushort Key { get; }
    internal int Modifiers { get; }

    private Shortcut(ushort key, int modifiers)
    {
        Key = key;
        Modifiers = modifiers;
    }

    internal static Shortcut? Parse(string name, int mods)
    {
        if (mods is < 0 or > 15) return null;
        ushort key = name switch
        {
            "Ctrl" when mods == 0 => 0x11, "Alt" when mods == 0 => 0x12,
            "Shift" when mods == 0 => 0x10, "Win" when mods == 0 => 0x5B,
            "Enter" => 0x0D, "Tab" => 0x09, "Esc" => 0x1B, "Backspace" => 0x08,
            "Delete" => 0x2E, "Space" => 0x20, "Insert" => 0x2D,
            "PageUp" => 0x21, "PageDown" => 0x22, "End" => 0x23, "Home" => 0x24,
            "Left" => 0x25, "Up" => 0x26, "Right" => 0x27, "Down" => 0x28,
            ['F', >= '1' and <= '9'] => (ushort)(0x70 + name[1] - '1'),
            "F10" => 0x79, "F11" => 0x7A, "F12" => 0x7B,
            _ => 0
        };
        if (key != 0) return new Shortcut(key, mods);
        if (mods == 0 || name.Length != 1) return null;
        var c = name[0];
        if (c is >= 'A' and <= 'Z' or >= '0' and <= '9') return new Shortcut(c, mods);

        const string plain = "0123456789-=[]\\;',./\u0060";
        const string shifted = ")!@#$%^&*(_+{}|:\"<>?~";
        ReadOnlySpan<ushort> oem = [0xBD, 0xBB, 0xDB, 0xDD, 0xDC, 0xBA, 0xDE, 0xBC, 0xBE, 0xBF, 0xC0];
        int i = plain.IndexOf(c);
        if (i < 0)
        {
            i = shifted.IndexOf(c);
            if (i < 0) return null;
            mods |= 4;
        }
        return new Shortcut(i < 10 ? plain[i] : oem[i - 10], mods);
    }
}

internal static partial class NativeEdit
{
    internal static bool SendShortcut(Shortcut shortcut, Func<bool> focused) =>
        Dispatch(shortcut, focused, Down, Insert);

    internal static bool Dispatch(Shortcut shortcut, Func<bool> focused,
        Func<int, bool> down, Func<Input[], uint> insert)
    {
        Span<ushort> keys = stackalloc ushort[5];
        int count = 0;
        if ((shortcut.Modifiers & 1) != 0) keys[count++] = 0x11;
        if ((shortcut.Modifiers & 2) != 0) keys[count++] = 0x12;
        if ((shortcut.Modifiers & 4) != 0) keys[count++] = 0x10;
        if ((shortcut.Modifiers & 8) != 0) keys[count++] = 0x5B;
        keys[count++] = shortcut.Key;
        var inputs = new Input[count * 2];
        for (int i = 0; i < count; i++)
        {
            ushort key = keys[i];
            uint extended = key is 0x5B or >= 0x21 and <= 0x28 or 0x2D or 0x2E ? 1u : 0u;
            inputs[i] = new Input { Type = 1, Key = key, Flags = extended };
            inputs[^(i + 1)] = new Input { Type = 1, Key = key, Flags = extended | 2u };
        }

        if (IntPtr.Size != 8 || !focused() || !ModifiersFree(down) || down(shortcut.Key)) return false;
        var sent = insert(inputs);
        if (sent == inputs.Length) return true;
        if (sent > 0 && sent < inputs.Length)
        {
            // Only unwind the unmatched downs in the accepted prefix.
            // Never replay a main key or issue another key-down after a partial write.
            int held = Math.Min((int)sent, inputs.Length - (int)sent);
            insert(inputs[^held..]);
        }
        return false;
    }
}
