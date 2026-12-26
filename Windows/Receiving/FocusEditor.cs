using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Windows.Automation;
using System.Windows.Automation.Text;

namespace InputLink;

internal sealed record TargetInfo(string Key, string Kind, bool Multiline, TextSnapshot? Snapshot);
internal sealed record TextSnapshot(string Text, int Anchor, int Head)
{
    public override string ToString() => nameof(TextSnapshot); // Never format the editor buffer.
}

// Serial, background-thread use only. Nothing here subscribes to global input events.
// The owner polls only during an authorized foreground subscription.
internal sealed class FocusEditor(CancellationToken stop = default) : IDisposable
{
    private volatile bool disposed;
    private bool Stopped => disposed || stop.IsCancellationRequested;
    private string? mirrorKey;
    private (string Key, int Anchor, int Head)? selection;
    private sealed record Field(NativeEdit.Window Window, string Key, string Kind, bool Multiline,
        bool Native, bool Rich, AutomationElement? PlainBox = null);

    public void Dispose() { disposed = true; mirrorKey = null; selection = null; }

    internal static string Normalize(string text) => text.Replace("\r\n", "\n").Replace('\r', '\n');

    private static bool Unavailable(Exception ex) => ex is InvalidOperationException or ArgumentException
        or ElementNotAvailableException or ElementNotEnabledException or COMException or Win32Exception
        or UnauthorizedAccessException or NotSupportedException or TimeoutException;

    private Field? Find()
    {
        if (Stopped || NativeEdit.Foreground() is not { } win || !NativeEdit.StandardUser(win.Pid)) return null;
        using var process = Process.GetProcessById(win.Pid);
        if (process.ProcessName.ToLowerInvariant() is "credentialuibroker" or "consent" or "logonui"
            or "winlogon" or "lockapp" or "lsass" or "shellexperiencehost" or "startmenuexperiencehost"
            or "searchhost" or "windowsterminal" or "conhost" or "openconsole" or "explorer") return null;
        var cls = NativeEdit.Class(win.Handle).ToLowerInvariant();
        if (cls.Length == 0) return null;
        var id = $"{win.Pid}/{win.Foreground}/{win.Handle}/{cls}";
        bool rich = cls is "richedit20w" or "richedit50w" or "richeditd2dpt" or "richeditd2d"
            || cls.StartsWith("windowsforms10.richedit", StringComparison.Ordinal);
        if (rich || cls == "edit" || cls.StartsWith("windowsforms10.edit.", StringComparison.Ordinal))
        {
            if (!NativeEdit.Describe(win.Handle, out var kind, out var multi)) return null;
            return new Field(win, $"{id}/{kind}/{multi}", kind, multi, true, rich);
        }

        // An HWND may host many controls (WPF, Chromium). The UIA runtime ID is also
        // required so moving among them cannot redirect a pending edit.
        var box = AutomationElement.FocusedElement;
        if (box is null) return null;
        var info = box.Current;
        if (info.ProcessId != win.Pid || !info.HasKeyboardFocus || !info.IsEnabled ||
            info.ControlType != ControlType.Edit && info.ControlType != ControlType.Document) return null;
        var rid = box.GetRuntimeId();
        if (rid == null || rid.Length == 0) return null;
        id += "/" + string.Join('.', rid);
        // Do not request any value or text pattern on a password control.
        if (info.IsPassword) return new Field(win, id + "/password", "password", false, false, false);
        if (box.TryGetCurrentPattern(ValuePattern.Pattern, out var vp))
        {
            if (((ValuePattern)vp).Current.IsReadOnly) return null;
        }
        else if (!box.TryGetCurrentPattern(TextPattern.Pattern, out var tp) ||
            ((TextPattern)tp).DocumentRange.GetAttributeValue(TextPattern.IsReadOnlyAttribute) is not false)
            return null;

        // ValuePattern rewrites the entire value. Restrict it to plain WPF TextBox;
        // never flatten a rich document, a browser editor or a custom formatted field.
        bool plain = info.FrameworkId == "WPF" && info.ClassName == "TextBox" && vp != null;
        return new Field(win, id + "/text", "text", false, false, false, plain ? box : null);
    }

    private bool Current(Field field)
    {
        if (Stopped || NativeEdit.Foreground() != field.Window) return false;
        bool same = field.Native
            ? NativeEdit.Describe(field.Window.Handle, out var kind, out var multi) &&
              kind == field.Kind && multi == field.Multiline
            : Find()?.Key == field.Key;
        // UI Automation providers and cross-process messages can take time.
        return same && !Stopped && NativeEdit.Foreground() == field.Window;
    }

    public TargetInfo? Probe(bool mirror)
    {
        mirrorKey = null;
        try
        {
            var field = Find();
            if (field == null) { selection = null; return null; }
            TextSnapshot? value = null;
            if (mirror && field.Kind != "password" && Current(field))
            {
                var raw = field.Native ? NativeEdit.Snapshot(field.Window.Handle, field.Rich)
                    : field.PlainBox is { } box ? ReadBox(box) : null;
                if (raw != null && raw.Valid())
                {
                    value = raw;
                    // EM_GETSEL and UIA report sorted endpoints, even on reverse drags.
                    if (selection is { } prior && prior.Key == field.Key &&
                        prior.Anchor == raw.Head && prior.Head == raw.Anchor)
                        value = raw with { Anchor = prior.Anchor, Head = prior.Head };
                }
            }
            if (!Current(field)) return null;
            if (value != null) mirrorKey = field.Key;
            selection = value == null ? null : (field.Key, value.Anchor, value.Head);
            bool multi = field.Multiline || field.PlainBox != null && value?.Text.Contains('\n') == true;
            return new TargetInfo(field.Key, field.Kind, multi, value);
        }
        catch (Exception ex) when (Unavailable(ex)) { selection = null; return null; }
    }

    public bool Apply(string key, TextSnapshot before, TextSnapshot after)
    {
        try
        {
            if (key != mirrorKey || !after.Valid() || after.Text.Contains('\r') ||
                Probe(true) is not { Snapshot: { } live } target ||
                target.Key != key || live != before || Find() is not { } field || field.Key != key ||
                field.Kind == "password" || !Current(field)) return false;
            if (before == after) return true;

            if (field.Native)
            {
                nint hwnd = field.Window.Handle;
                if (before.Text != after.Text)
                {
                    var (start, end, insert) = Fields.Delta(before, after);
                    if (!field.Multiline && insert.Contains('\n')) return false;
                    // Some editors reformat their value in response to selection changes.
                    // Never overwrite a range unless the control still confirms it.
                    if (start != Math.Min(before.Anchor, before.Head) || end != Math.Max(before.Anchor, before.Head))
                    {
                        if (!NativeEdit.Select(hwnd, field.Rich, before.Text, start, end) || !Current(field))
                            return false;
                        var selected = NativeEdit.Snapshot(hwnd, field.Rich);
                        if (selected != new TextSnapshot(before.Text, start, end)) return false;
                    }
                    if (!Current(field) || !NativeEdit.Replace(hwnd, insert)) return false;
                }
                if (!Current(field) ||
                    !NativeEdit.Select(hwnd, field.Rich, after.Text, after.Anchor, after.Head)) return false;
                NativeEdit.Scroll(hwnd);
            }
            else if (field.PlainBox is not { } box || !WriteBox(field, box, before, after)) return false;

            selection = (key, after.Anchor, after.Head);
            return Probe(true) is { } result && result.Key == key && result.Snapshot == after;
        }
        catch (Exception ex) when (Unavailable(ex)) { return false; }
    }

    public bool Edit(string key, string kind, string text, int count, bool select)
    {
        try
        {
            if (Find() is not { } field || field.Key != key) return false;
            selection = null;
            if (kind is "commit" or "paste")
            {
                if (count != 1 || select || text.Length == 0 || !text.Fits()) return false;
                text = Normalize(text);
                if (!field.Multiline && text.Contains('\n')) return false;
                return field.Native
                    ? Current(field) && NativeEdit.Replace(field.Window.Handle, text)
                    : NativeEdit.Type(text, () => Current(field));
            }
            if (text.Length != 0 || (!field.Multiline && kind is "up" or "down")) return false;
            return NativeEdit.Navigate(kind, count, select, () => Current(field));
        }
        catch (Exception ex) when (Unavailable(ex)) { return false; }
    }

    private static TextSnapshot? ReadBox(AutomationElement box)
    {
        if (!box.TryGetCurrentPattern(TextPattern.Pattern, out var pattern)) return null;
        var text = (TextPattern)pattern;
        var ranges = text.GetSelection();
        if (ranges is not { Length: 1 }) return null;
        var doc = text.DocumentRange;
        var raw = doc.GetText(Fields.MaxBytes + 1);
        if (raw.Length > Fields.MaxBytes || raw != ((ValuePattern)box.GetCurrentPattern(ValuePattern.Pattern)).Current.Value)
            return null;
        var prefix = doc.Clone();
        prefix.MoveEndpointByRange(TextPatternRangeEndpoint.End, ranges[0], TextPatternRangeEndpoint.Start);
        int start = Normalize(prefix.GetText(Fields.MaxBytes + 1)).Length;
        int end = start + Normalize(ranges[0].GetText(Fields.MaxBytes + 1)).Length;
        return new TextSnapshot(Normalize(raw), start, end);
    }

    private bool WriteBox(Field field, AutomationElement box, TextSnapshot before, TextSnapshot after)
    {
        if (before.Text != after.Text)
        {
            if (after.Text.Contains('\n') && !before.Text.Contains('\n')) return false;
            var value = (ValuePattern)box.GetCurrentPattern(ValuePattern.Pattern);
            if (!Current(field)) return false;
            value.SetValue(after.Text.Replace("\n", "\r\n"));
        }

        var doc = ((TextPattern)box.GetCurrentPattern(TextPattern.Pattern)).DocumentRange;
        int low = Math.Min(after.Anchor, after.Head), high = Math.Max(after.Anchor, after.Head);
        var range = Prefix(doc, after.Text, high);
        if (range == null) return false;
        var start = low == high ? range : Prefix(doc, after.Text, low);
        if (start == null || !Current(field)) return false;
        range.MoveEndpointByRange(TextPatternRangeEndpoint.Start, start, TextPatternRangeEndpoint.End);
        range.Select();
        return true;
    }

    // UIA Character units can cover multiple UTF-16 code units (emoji, combining
    // marks). Find an exact boundary using the provider's own measured prefixes.
    private static TextPatternRange? Prefix(TextPatternRange doc, string text, int offset)
    {
        int min = 0, max = offset, units = offset;
        while (min <= max)
        {
            var range = doc.Clone();
            range.MoveEndpointByRange(TextPatternRangeEndpoint.End, doc, TextPatternRangeEndpoint.Start);
            int moved = range.MoveEndpointByUnit(TextPatternRangeEndpoint.End, TextUnit.Character, units);
            var prefix = Normalize(range.GetText(Fields.MaxBytes + 1));
            if (!text.StartsWith(prefix, StringComparison.Ordinal)) return null;
            if (prefix.Length == offset) return range;
            if (prefix.Length > offset) max = Math.Min(moved, units) - 1;
            else min = units + 1;
            units = (min + max) / 2;
        }
        return null;
    }
}
