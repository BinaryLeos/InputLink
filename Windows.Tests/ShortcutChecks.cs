using System.Text.Json;
using InputLink;

internal static class ShortcutChecks
{
    private static void Check(bool result, string label)
    {
        if (!result) throw new InvalidOperationException(label);
    }

    internal static void Run()
    {
        AllowedKeys();
        Session();
        LineBreaks();
        SecretKeys();
        Events();
        Console.WriteLine("Shortcut negotiation, controlled line breaks, focus changes, replay, key mapping and release checks OK");
    }

    private static void AllowedKeys()
    {
        foreach (var name in new[] { "Ctrl", "Alt", "Shift", "Win" })
            Check(Shortcut.Parse(name, 0) != null && Shortcut.Parse(name, 1) == null,
                "Modifiers can be single taps only");
        foreach (string name in new[] { "Enter", "Tab", "Esc", "Backspace", "Delete", "Space",
                     "Left", "Right", "Up", "Down", "Home", "End", "Insert", "PageUp", "PageDown" })
            for (var mask = 0; mask <= 15; mask++)
                Check(Shortcut.Parse(name, mask)?.Modifiers == mask, "Navigation and editing key masks");
        for (var i = 1; i <= 12; i++)
            Check(Shortcut.Parse($"F{i}", 0)?.Key == 0x6F + i, "Function keys");
        for (char c = '!'; c <= '~'; c++)
        {
            string key = c.ToString();
            Check(Shortcut.Parse(key, 0) == null, "No standalone character keys");
            Check((Shortcut.Parse(key, 1) != null) == !char.IsAsciiLetterLower(c), "Canonical US main key");
        }
        foreach (string invalid in new[] { "", "a", "F0", "F01", "F13", "Enter ", "\n", "\0", "Ｃ", "汉",
                     "Ctrl+C", "VK_ESCAPE", "Meta", "Shift+Enter", "91", "Enter\nTab", "0x1B", "send", " " })
            Check(Shortcut.Parse(invalid, 0) == null && Shortcut.Parse(invalid, 1) == null,
                "Reject arbitrary input and noncanonical key names");
        Check(Shortcut.Parse("Tab", 16) == null && Shortcut.Parse("Tab", -1) == null &&
              Shortcut.Parse("Tab", int.MaxValue) == null &&
              Shortcut.Parse("C", 1) is { Key: 0x43, Modifiers: 1 } &&
              Shortcut.Parse("1", 2) is { Key: 0x31, Modifiers: 2 } &&
              Shortcut.Parse("!", 2) is { Key: 0x31, Modifiers: 6 } &&
              Shortcut.Parse("?", 1) is { Key: 0xBF, Modifiers: 5 } &&
              Shortcut.Parse("+", 5) is { Key: 0xBB, Modifiers: 5 } &&
              Shortcut.Parse("\\", 4) is { Key: 0xDC, Modifiers: 4 }, "US punctuation and mask bounds");

        Check(ShortcutFocus.Interactive(1, 3, 3, 0, 1) &&
              !ShortcutFocus.Interactive(1, 3, 3, 4, 1) && !ShortcutFocus.Interactive(1, 3, 3, 0, 0) &&
              !ShortcutFocus.Interactive(1, 3, 3, 0, -1) && !ShortcutFocus.Interactive(1, 3, 4, 0, 1) &&
              !ShortcutFocus.Interactive(1, 0, 0, 0, 1) && !ShortcutFocus.Interactive(0, 3, 3, 0, 1),
              "Locked, disconnected, invalid or different session");
        foreach (var process in new[] { "Explorer", "StartMenuExperienceHost", "SearchHost", "notepad" })
            Check(ShortcutFocus.AllowedProcess(process), "Ordinary desktop target");
        foreach (var process in new[] { "", "Consent", "LogonUI", "CredentialUIBroker", "WinLogon",
                     "LockApp", "lsass", "WindowsTerminal", "conhost", "OpenConsole" })
            Check(!ShortcutFocus.AllowedProcess(process), "Protected desktop target");
    }

    // This uses synthetic window identities and an event counter. It never queries or
    // changes the real desktop, keyboard, clipboard or editor.
    private static void Session()
    {
        var notices = new List<JsonElement>();
        var original = new ShortcutFocus(new NativeEdit.Window(123, 456, 789), "edit", 0);
        ShortcutFocus? focus = null;
        bool active = true;
        int probes = 0, delivered = 0;
        var session = new ShortcutSession(() => { probes++; return focus; },
            (_, valid) => { if (!valid()) return false; delivered++; return true; },
            msg => { notices.Add(JsonSerializer.SerializeToElement(msg)); return true; }, () => active);
        const string lease = "lease1";
        static JsonElement Ready(string lease) => JsonSerializer.SerializeToElement(new { type = "ready", lease, shortcuts = true });
        static JsonElement Key(string id, int seq, string lease = "lease1", string key = "Tab", int mods = 0) =>
            JsonSerializer.SerializeToElement(new { type = "shortcut", lease, id, seq, key, mods });
        bool Try(JsonElement msg) => session.Receive(msg, Environment.TickCount64);

        session.Subscribe(JsonSerializer.SerializeToElement(new { type = "ready", lease }), lease);
        session.Refresh(false);
        session.Subscribe(Ready("other"), lease);
        session.Refresh(false);
        Check(probes == 0 && notices.Count == 0 && !Try(Key("", 1)), "Older sender remains unchanged");
        session.Subscribe(Ready(lease), lease);
        session.Refresh(false);
        var first = notices.Single();
        Check(first.Str("type") == "keyTarget" && first.Str("platform") == "windows" &&
              first.Str("lease") == lease && first.Str("id") == "" && first.EnumerateObject().Count() == 4 &&
              !Try(Key("", 1)), "Platform announced with no keyboard target or text");
        focus = original;
        session.Refresh(false);
        session.Refresh(false);
        string id = notices[^1].Str("id");
        Check(notices.Count == 2 && id.Ticket(), "Stable target has a single current ticket");
        Check(!Try(Key(id, 1, "old")) && !Try(Key("wrong", 1)) && !Try(Key(id, 2)) &&
              !Try(Key(id, 0)) && Try(Key(id, 1, key: "Enter", mods: 4)) && !Try(Key(id, 1)) &&
              delivered == 1, "Exact lease, target and strict shortcut sequence");
        Check(!Try(Key(id, 2, key: "A")) && !Try(Key(id, 2)) &&
              !Try(JsonSerializer.SerializeToElement(new { type = "shortcut", lease, id, seq = 3, key = "Enter" })) &&
              !Try(Key(id, 4, mods: 16)) && !session.Receive(Key(id, 5), Environment.TickCount64 - 10000),
              "Invalid, missing and stale events cannot execute");
        session.Refresh(true);
        Check(!Try(Key(id, 6)), "Composition blocks a shortcut");
        session.Refresh(false);
        Check(!Try(Key(id, 6)) && Try(Key(id, 7)) && delivered == 2, "No deferred replay after composition");
        Check(!session.Receive(Key(id, 8), Environment.TickCount64, fileBusy: true) && !Try(Key(id, 8)),
            "An attachment in progress consumes but does not execute the key");

        focus = original with { RuntimeId = "button" };
        Check(!Try(Key(id, 9)), "Focus changed between notification and send");
        session.Refresh(false);
        var button = notices[^1].Str("id");
        Check(button != id && !Try(Key(id, 9)) && Try(Key(button, 1, key: "Enter")),
            "A different component in one HWND accepts only fresh clicks");
        focus = focus with { Generation = 1 };
        Check(!Try(Key(button, 2)), "Rapid session lock/reconnect invalidates the ticket");
        session.Refresh(false);
        var fresh = notices[^1].Str("id");
        Check(fresh != button && !Try(Key(button, 2)), "Session generation renewal");
        focus = null;
        session.Refresh(false);
        Check(notices[^1].Str("id") == "" && !Try(Key(fresh, 1)), "No stale target when unavailable");
        focus = original;
        session.Subscribe(Ready("other"), "other");
        session.Refresh(false);
        string other = notices[^1].Str("id");
        Check(other != id && !Try(Key(id, 1, "other")) && Try(Key(other, 1, "other")), "New subscription");
        active = false;
        Check(!Try(Key(other, 2, "other")), "An idle queued while the worker is busy invalidates the session");
        active = true;
        session.Revoke();
        Check(notices[^1].Str("id") == "" && !Try(Key(other, 2, "other")) && delivered == 4,
            "Failure clears the active capability");
        session.Subscribe(JsonSerializer.SerializeToElement(new { type = "idle" }), "");
        int count = notices.Count;
        session.Refresh(false);
        Check(notices.Count == count && !Try(Key(other, 2, "other")), "Idle does not poll or replay");
    }

    private static void LineBreaks()
    {
        static bool Multi(string framework, string cls) => new AutomationEdit(null!, null, framework, cls).Multiline;
        Check(Multi("Qt", "mmui::ChatInputField") && Multi("Qt", "QTextEdit") &&
              Multi("Chrome", "editor ProseMirror") && !Multi("Chrome", "NotProseMirror") &&
              !Multi("Qt", "QLineEdit") && !Multi("WPF", "TextBox"), "Only known multiline automation editors");
        const string lease = "foreground";
        var original = new ShortcutFocus(new NativeEdit.Window(123, 456, 789), "chat", 1);
        var focus = original;
        string id = "";
        int sent = 0, reads = 0;
        bool active = true, matches = true, changeDuringRead = false;
        var session = new ShortcutSession(() => focus, (chord, valid) =>
        {
            if (!valid()) return false;
            Check(chord is { Key: 13, Modifiers: 4 }, "Only fixed Shift+Enter");
            sent++;
            return true;
        }, msg => { id = JsonSerializer.SerializeToElement(msg).Str("id"); return true; }, () => active);
        var before = new TextSnapshot("a\uFFFCb", 2, 1);
        var field = new TargetInfo("chat", "text", true, before, Chat: true, Mixed: true, ShiftEnter: true);
        var segment = field with { Snapshot = null, Mixed = false };
        var current = field;
        var expected = new TextSnapshot("a\nb", 2, 2);
        bool Try(JsonElement msg, TargetInfo target, TextSnapshot? after, bool busy = false, long age = 0) =>
            session.LineBreak(msg, Environment.TickCount64 - age, busy, target, after, () =>
            {
                if (changeDuringRead) focus = original with { Generation = 2 };
                return current;
            }, (next, live) => { reads++; return live() && matches && next == expected; });
        JsonElement Patch(string text = "\n", int start = 1, int cs = -1, int ce = -1) =>
            JsonSerializer.SerializeToElement(new { type = "patch", lineKey = id, text, start, end = 2,
                anchor = 2, head = 2, cs, ce });
        JsonElement Commit(string kind = "commit", string text = "\n", bool select = false, int count = 1) =>
            JsonSerializer.SerializeToElement(new { type = "edit", lineKey = id, kind, text, select, count });

        session.Subscribe(JsonSerializer.SerializeToElement(new { type = "ready", lease }), lease);
        Check(!session.OffersLine(field), "No Shift+Enter offer to legacy peers");
        session.Subscribe(JsonSerializer.SerializeToElement(new { type = "ready", lease, shortcuts = true }), lease);
        session.Refresh(false);
        Check(session.OffersLine(field) && !session.OffersLine(field with { Kind = "password" }) &&
              !session.OffersLine(field with { Multiline = false }) &&
              !session.OffersLine(field with { ShiftEnter = false }), "No native, secret or single-line offer");
        var patch = Patch();
        Check(!Try(Patch("\r\n"), field, expected) && !Try(Patch(start: 0), field, expected) &&
              !Try(Patch(cs: 1, ce: 2), field, expected) && !Try(patch, field, expected with { Text = "a\nc" }) &&
              !Try(patch, field, expected with { Head = 1 }) && !Try(Commit(), field, null) &&
              !Try(patch, field, expected, busy: true) && !Try(patch, field, expected, age: 5000),
              "Require exact committed replacement of the selection, current request and no file transfer");
        current = field with { Snapshot = before with { Text = "b\uFFFCb" } };
        Check(!Try(patch, field, expected), "Live text changed");
        current = field with { Snapshot = before with { Head = 2 } };
        Check(!Try(patch, field, expected), "Live selection changed");
        current = field;
        session.Refresh(true);
        Check(!Try(patch, field, expected), "Active composition blocks a marked patch");
        session.Refresh(false);
        active = false;
        Check(!Try(patch, field, expected), "Interrupted subscription");
        active = true;
        changeDuringRead = true;
        Check(!Try(patch, field, expected) && sent == 0 && reads == 0, "Recheck focus after reading");
        changeDuringRead = false;
        focus = original;
        Check(Try(patch, field, before.Patched(patch)) && sent == 1 && reads == 1,
              "Reverse selection with inline image, exact LF and confirmed result");
        matches = false;
        Check(!Try(patch, field, expected) && sent == 2 && reads == 2, "Failed readback never retries");
        Check(!Try(Commit(), segment, null), "Cannot disguise a mirrored editor as a segment");
        current = segment;
        Check(!Try(Commit("paste"), segment, null) && !Try(Commit(text: "\n\n"), segment, null) &&
              !Try(Commit(select: true), segment, null) && !Try(Commit(count: 2), segment, null) &&
              !Try(patch, segment, null) && !Try(JsonSerializer.SerializeToElement(new { type = "edit",
                  kind = "commit", text = "\n", select = false, count = 1 }), segment, null) && sent == 2,
              "Only a tagged single LF commit is accepted in segment mode");
        var commit = Commit();
        Check(Try(commit, segment, null) && sent == 3 && reads == 2, "Segment does not read back text");
        var key = JsonSerializer.SerializeToElement(new { type = "shortcut", lease, id, seq = 1, key = "Enter", mods = 4 });
        Check(session.Receive(key, Environment.TickCount64) && !session.Receive(key, Environment.TickCount64) &&
              sent == 4, "Marked edits do not spend a toolbar sequence");
        focus = original with { RuntimeId = "new" };
        session.Refresh(false);
        Check(!Try(commit, segment, null) && sent == 4, "Previous keyboard ticket cannot insert a line");
    }

    // Synthetic identities and an injected event sink only. No desktop probe,
    // real keyboard input, value pattern or editor content is used here.
    private static void SecretKeys()
    {
        const string lease = "live", ticket = "edit";
        int sequence = 0, held = 0, reads = 0, probes = 0;
        bool active = true, interrupt = false;
        var events = new List<int>();
        var notices = new List<JsonElement>();
        var field = new TargetInfo("control", "password", false, null) { SecretGeneration = 5 };
        TargetInfo? focus = field;
        var session = new ShortcutSession(
            () => { probes++; return new ShortcutFocus(new NativeEdit.Window(1, 2, 3), "other", 5); },
            (chord, valid) => NativeEdit.Dispatch(chord, valid, key => key == held, batch =>
            {
                Check(batch is [{ Key: 13 or 27, Flags: 0 }, { Flags: 2 }] && batch[0].Key == batch[1].Key,
                    "Only one unmodified Enter or Escape press and release");
                events.Add(batch[0].Key);
                return (uint)batch.Length;
            }), msg => { notices.Add(JsonSerializer.SerializeToElement(msg)); return true; }, () => active);
        static JsonElement Json(object frame) => JsonSerializer.SerializeToElement(frame);
        JsonElement Edit(string kind = "enter", string id = ticket, int? seq = null, string text = "",
            int count = 1, bool select = false) =>
            Json(new { type = "edit", id, seq = seq ?? sequence + 1, kind, text, count, select });
        bool Try(JsonElement edit, long age = 0, bool busy = false) =>
            ReceiverSession.TakeEdit(edit, ticket, ref sequence) &&
            session.SecretEdit(edit, Environment.TickCount64 - age, busy, field, () =>
            {
                reads++;
                if (interrupt) active = false;
                return focus;
            });

        Check(FocusEditor.AllowedEditor("notepad") && FocusEditor.AllowedEditor("ordinary"),
            "Ordinary application editor");
        foreach (var process in new[] { "", "CredentialUIBroker", "consent", "LogonUI", "LockApp",
                     "SecurityHealthHost", "WindowsSecurity", "CredentialUI", "SearchHost", "Explorer", "conhost" })
            Check(!FocusEditor.AllowedEditor(process), "Protected process or shell");
        session.Subscribe(Json(new { type = "ready", lease, shortcuts = true }), lease);
        session.Refresh(false, secret: true);
        Check(!session.OffersSecret(field) && !Try(Edit()) && notices.Single().Str("id") == "" && probes == 0,
            "An old peer or the general shortcut capability cannot authorize secret keys");
        session.Subscribe(Json(new { type = "ready", lease = "wrong", secretKeys = true }), lease);
        Check(!session.OffersSecret(field), "Invalid lease");
        session.Subscribe(Json(new { type = "ready", lease, secretKeys = true }), lease);
        session.Refresh(false, secret: true);
        Check(session.OffersSecret(field) && !session.OffersSecret(field with { Kind = "number" }) &&
              !session.OffersSecret(field with { Kind = "text" }) &&
              !session.OffersSecret(field with { SecretGeneration = null }) &&
              !session.OffersSecret(field with { Snapshot = new("", 0, 0) }) && notices.Count == 1,
              "Independent negotiation requires a verified non-mirrored secret field");
        var first = Edit();
        Check(!Try(Edit(id: "old")) && !Try(Edit(seq: sequence + 2)) && Try(first) && !Try(first) &&
              Try(Edit("escape")) && events.SequenceEqual([13, 27]) && reads == 2, "Edit ticket, order and replay");
        Check(!Try(Edit("Tab")) && !Try(Edit(text: "\n")) && !Try(Edit(count: 2)) && !Try(Edit(select: true)) &&
              !Try(Json(new { type = "edit", id = ticket, seq = sequence + 1, kind = "enter", count = 1, select = false })) &&
              !Try(Json(new { type = "edit", id = ticket, seq = sequence + 1, kind = "enter", text = "",
                  count = 1, select = false, mods = 1 })) &&
              !Try(Json(new { type = "edit", id = ticket, seq = sequence + 1, kind = "escape", text = "",
                  count = 1, select = false, lineKey = "other" })) && reads == 2, "Strict command shape");
        session.Refresh(true, secret: true);
        var blocked = Edit();
        Check(!Try(blocked), "Blocked while composing even without a keyboard subscription");
        session.Refresh(false, secret: true);
        Check(!Try(blocked) && !Try(Edit(), busy: true) && !Try(Edit(), age: 5000) && reads == 2,
            "No delayed, busy or stale requests");
        foreach (var wrong in new[] { null, field with { Key = "other" }, field with { Kind = "text" },
                     field with { Kind = "pin" }, field with { SecretGeneration = 6 } })
        {
            focus = wrong;
            Check(!Try(Edit()), "Lost, changed, unmasked or reconnected target");
        }
        focus = field;
        foreach (int key in new[] { 13, 16, 17, 18, 91, 92 })
        {
            held = key;
            Check(!Try(Edit()), "Held key or modifier blocks dispatch");
        }
        held = 0;
        interrupt = true;
        Check(!Try(Edit()) && !Try(Edit()) && events.Count == 2, "Interruption during verification or before dispatch");
        interrupt = false;
        active = true;
        session.Subscribe(Json(new { type = "ready", lease, secretKeys = true, shortcuts = true }), lease);
        session.Refresh(false);
        var old = notices[^1].Str("id");
        session.Refresh(false, secret: true);
        focus = field = field with { Kind = "pin" };
        Check(old.Ticket() && notices[^1].Str("id") == "" && !session.Receive(Json(new { type = "shortcut",
            lease, id = old, seq = 1, key = "Enter", mods = 0 }), Environment.TickCount64) &&
            Try(Edit("escape")) && events.SequenceEqual([13, 27, 27]), "PIN never grants a general shortcut");
        session.Subscribe(Json(new { type = "idle" }), "");
        Check(!Try(Edit()) && events.Count == 3, "Idle revokes password controls");
        Console.WriteLine("Password and PIN negotiation, isolated Enter/Esc, interruptions and replay OK");
    }

    private static void Events()
    {
        var calls = new List<NativeEdit.Input[]>();
        bool Send(string name, int mods, int held = 0, bool focused = true, int limit = 100)
        {
            calls.Clear();
            return NativeEdit.Dispatch(Shortcut.Parse(name, mods)!, () => focused, k => k == held,
                batch => { calls.Add(batch); return (uint)Math.Min(batch.Length, limit); });
        }
        Check(Send("Enter", 4) && calls.Single().Select(i => (int)i.Key).SequenceEqual([16, 13, 13, 16]) &&
              calls[0].Select(i => (int)i.Flags).SequenceEqual([0, 0, 2, 2]), "One grouped Shift+Enter");
        Check(Send("Enter", 0) && calls.Single().Length == 2, "Plain Enter");
        Check(Send("Win", 0) && calls.Single().Select(i => (int)i.Flags).SequenceEqual([1, 3]),
            "Extended Windows key press and release");
        Check(Send("Delete", 15) &&
              calls.Single().Select(i => (int)i.Key).SequenceEqual([17, 18, 16, 91, 46, 46, 91, 16, 18, 17]) &&
              calls[0].Select(i => (int)i.Flags).SequenceEqual([0, 0, 0, 1, 1, 3, 3, 2, 2, 2]) &&
              calls[0].All(i => i.Type == 1 && i.Unit == 0), "Reverse release and extended keys");
        foreach (int held in new[] { 16, 17, 18, 91, 92, 27 })
            Check(!Send("Esc", 5, held) && calls.Count == 0, "Physical modifier or main key collision");
        Check(!Send("Esc", 5, focused: false) && calls.Count == 0, "Final focus check");
        Check(!Send("Esc", 5, limit: 0) && calls.Count == 1, "A blocked injection is never retried");
        for (int n = 1; n < 10; n++)
        {
            Check(!Send("Delete", 15, limit: n) && calls.Count == 2, "Abort partial writes");
            var prefix = calls[0].Take(n).Concat(calls[1]).ToArray();
            Check(calls[1].All(i => (i.Flags & 2) != 0) &&
                  prefix.GroupBy(i => i.Key).All(g => g.Count() == 2 && (g.First().Flags ^ g.Last().Flags) == 2),
                "Only outstanding keys are released after an incomplete write");
        }
    }
}
