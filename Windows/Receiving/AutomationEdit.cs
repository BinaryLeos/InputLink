using System.Diagnostics;
using System.Windows.Automation;
using System.Windows.Automation.Text;
using static System.Windows.Automation.Text.TextPatternRangeEndpoint;

namespace InputLink;

// Scoped to one writable, non-password Edit. Neither an enclosing page nor
// another control sharing the same window is a valid source for these ranges.
internal sealed class AutomationEdit(AutomationElement box, ValuePattern? value, string framework,
    string className, bool chat = false)
{
    private const int Limit = Fields.MaxBytes + 1;
    private bool Plain => framework == "WPF" && className == "TextBox" && value != null;
    private bool ProseMirror => framework == "Chrome" &&
        className.Split(' ').Contains("ProseMirror", StringComparer.Ordinal);
    // Qt's document and selection offsets both count an embedded object as one UTF-16 unit.
    // Scope this to the identified WeChat composer, never a browser or a whole document.
    internal bool Mixed => chat && framework == "Qt" && className is "mmui::ChatInputField" or "ChatInputField";
    internal AutomationElement Element => box;
    internal bool Multiline => ProseMirror || framework == "Qt" &&
        (className.EndsWith("ChatInputField", StringComparison.Ordinal) ||
         className.EndsWith("TextEdit", StringComparison.Ordinal));

    private TextPattern? Pattern() =>
        box.TryGetCurrentPattern(TextPattern.Pattern, out var pattern) ? (TextPattern)pattern : null;

    private string Normalize(string text)
    {
        var normalized = FocusEditor.Normalize(text);
        return framework == "Qt" ? normalized.Replace('\u2028', '\n').Replace('\u2029', '\n') : normalized;
    }

    internal TextSnapshot? Read()
    {
        if (!Plain && framework is not ("Qt" or "Chrome")) return null;
        if (Pattern() is not { } text || text.GetSelection() is not { Length: 1 } ranges) return null;
        var doc = text.DocumentRange;
        var raw = Normalize(doc.GetText(Limit));
        if (raw.Length >= Limit || !Mixed && raw.Contains('\uFFFC')) return null;
        string? reported = value == null ? null : Normalize(value.Current.Value);
        if (reported != null && raw != reported &&
            !(framework == "Qt" && raw.Replace('\u00a0', ' ') == reported)) return null;

        // Chromium may identify the caret after the last character as just
        // beyond Document.End. Validate the complete split, not endpoint IDs.
        var range = ranges[0];
        var prefix = doc.Clone();
        prefix.MoveEndpointByRange(End, range, Start);
        var suffix = doc.Clone();
        suffix.MoveEndpointByRange(Start, range, End);
        return Snapshot(raw, Normalize(prefix.GetText(Limit)), Normalize(range.GetText(Limit)),
            Normalize(suffix.GetText(Limit)), ProseMirror);
    }

    internal static TextSnapshot? Snapshot(string raw, string left, string selected, string right, bool proseMirror)
    {
        if (left.Length + selected.Length + right.Length != raw.Length ||
            !raw.AsSpan().StartsWith(left) || !raw.AsSpan(left.Length).StartsWith(selected) ||
            !raw.AsSpan().EndsWith(right)) return null;
        // A completely empty ProseMirror paragraph contains a layout-only <br>.
        if (proseMirror && raw == "\n" && selected.Length == 0) return new TextSnapshot("", 0, 0);
        var result = new TextSnapshot(raw, left.Length, left.Length + selected.Length);
        return result.Valid() ? result : null;
    }

    internal bool Matches(string expected, int? low, int? high, Func<bool> current)
    {
        // Both Chromium's accessibility tree and keyboard input update asynchronously.
        // Only observe the result here. Never replay a partially accepted change.
        long started = Stopwatch.GetTimestamp();
        do
        {
            if (!current()) return false;
            if (Read() is { } live && live.Text == expected &&
                (low == null || live.Anchor == low && live.Head == high)) return true;
            Thread.Sleep(12);
        } while (Stopwatch.GetElapsedTime(started).TotalMilliseconds < 260);
        return false;
    }

    internal bool Write(TextSnapshot before, TextSnapshot after, Func<bool> current,
        Func<string, Func<bool>, bool>? paste = null)
    {
        if (before == after) return current() && Read() == before;
        int low = Math.Min(after.Anchor, after.Head), high = Math.Max(after.Anchor, after.Head);
        if (before.Text != after.Text)
        {
            if (Plain)
            {
                if (after.Text.Contains('\n') && !before.Text.Contains('\n') || !current()) return false;
                value!.SetValue(after.Text.Replace("\n", "\r\n"));
            }
            else
            {
                // SetValue can erase rich formatting, interpret markup or replace an
                // entire draft. Select and verify only the span that actually changed.
                var (start, end, insert) = Fields.Delta(before, after);
                // Check the actual UIA replacement interval, even if a peer sent an
                // equivalent patch covering a different occurrence of the same text.
                if (Mixed && !MixedDraft.Allows(before, start, end, insert)) return false;
                if (paste != null && Multiline)
                {
                    // A paste replaces only the current selection. Revalidate it immediately
                    // before Ctrl+V too: opening the clipboard may have had to wait.
                    var selected = new TextSnapshot(before.Text, start, end);
                    bool Ready() => current() && Read() == selected && current();
                    return start == Math.Min(before.Anchor, before.Head) && end == Math.Max(before.Anchor, before.Head)
                        && insert.Length != 0 && low == high && low == start + insert.Length
                        && paste(insert, Ready) && Matches(after.Text, low, high, current);
                }
                if (insert.Any(char.IsControl)) return false; // No simulated Enter, Tab or submit.
                if ((start != Math.Min(before.Anchor, before.Head) || end != Math.Max(before.Anchor, before.Head))
                    && !Select(before.Text, start, end, current)) return false;
                if (Read() != new TextSnapshot(before.Text, start, end)) return false;
                if (insert.Length == 0 ? !NativeEdit.Navigate("backspace", 1, false, current)
                    : !NativeEdit.Type(insert, current)) return false;
                if (low == high && low == start + insert.Length)
                    return Matches(after.Text, low, high, current);
            }
            if (!Matches(after.Text, null, null, current)) return false;
        }
        return Select(after.Text, low, high, current);
    }

    private bool Select(string expected, int low, int high, Func<bool> current)
    {
        if (Pattern()?.DocumentRange is not { } doc || Normalize(doc.GetText(Limit)) != expected) return false;
        var range = Prefix(doc, expected, high);
        if (range == null) return false;
        var start = low == high ? range : Prefix(doc, expected, low);
        if (start == null || !current()) return false;
        range.MoveEndpointByRange(Start, start, End);
        range.Select();
        return Matches(expected, low, high, current);
    }

    // UIA Character units may span several UTF-16 code units. Chromium can
    // also walk past this editor into the page. Never select such a range.
    private TextPatternRange? Prefix(TextPatternRange doc, string text, int offset)
    {
        int min = 0, max = offset, units = offset;
        while (min <= max)
        {
            var range = doc.Clone();
            if (offset == text.Length) return range;
            range.MoveEndpointByRange(End, doc, Start);
            if (units != 0) range.MoveEndpointByUnit(End, TextUnit.Character, units);
            if (range.CompareEndpoints(End, doc, End) > 0) max = units - 1;
            else
            {
                string prefix = Normalize(range.GetText(Limit));
                if (!text.StartsWith(prefix, StringComparison.Ordinal)) return null;
                if (prefix.Length == offset)
                {
                    if (framework != "Chrome") return range;
                    // Empty paragraphs can collapse into one LF. Check the other
                    // half before moving the real caret to an ambiguous position.
                    var tail = doc.Clone();
                    tail.MoveEndpointByRange(Start, range, End);
                    return text.AsSpan(offset).SequenceEqual(Normalize(tail.GetText(Limit))) ? range : null;
                }
                if (prefix.Length > offset) max = units - 1;
                else min = units + 1;
            }
            units = (min + max) / 2;
        }
        return null;
    }
}
