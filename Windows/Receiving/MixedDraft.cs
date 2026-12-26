namespace InputLink;

// This mapping contains no pixels or filenames. Each entry is the verified
// location of an inline object from this phone's current foreground session.
internal sealed class MixedDraft
{
    private const char ObjectMark = '\uFFFC';
    internal const int MaxObjects = 256; // Matches the Android span limit.
    private readonly Dictionary<int, string> images = [];

    internal void Clear() => images.Clear();
    internal Dictionary<int, string> Transfers() => new(images);

    internal object Mirror(TextSnapshot value, string epoch, int revision) => new
    {
        text = value.Text, anchor = value.Anchor, head = value.Head, epoch, revision,
        mixed = true, objects = images.Select(pair => new { pos = pair.Key, transfer = pair.Value }).ToArray()
    };

    // A marker may only disappear as part of the already selected range.
    // Inserting the character as text would not create a real embedded object.
    internal static bool Allows(TextSnapshot before, int start, int end, string inserted) =>
        start >= 0 && start <= end && end <= before.Text.Length && !inserted.Contains(ObjectMark) &&
        (!before.Text.AsSpan(start, end - start).Contains(ObjectMark) ||
         start == Math.Min(before.Anchor, before.Head) && end == Math.Max(before.Anchor, before.Head));

    // Called only after verifying the UIA result of the phone's patch.
    internal void Patched(TextSnapshot before, TextSnapshot after)
    {
        if (images.Count == 0 || before.Text == after.Text) return;
        var (start, end, insert) = Fields.Delta(before, after);
        Shift(start, end, insert.Length);
    }

    private void Shift(int start, int end, int length)
    {
        var previous = images.ToArray();
        images.Clear();
        foreach (var (pos, transfer) in previous)
        {
            if (pos < start) images.Add(pos, transfer);
            else if (pos >= end) images.Add(pos + length - (end - start), transfer);
        }
    }

    // A successful Ctrl+V alone does not establish that WeChat inserted a picture.
    // Require an exact insertion and the expected caret. A replacement of one
    // object with another may be indistinguishable from a rejected paste.
    internal void Observe(TextSnapshot before, TextSnapshot after, string? pastedImage)
    {
        if (pastedImage == null)
        {
            if (before.Text != after.Text) Clear();
            return;
        }
        int start = Math.Min(before.Anchor, before.Head), end = Math.Max(before.Anchor, before.Head);
        if (after.Anchor != start + 1 || after.Head != after.Anchor ||
            after.Text.Length != before.Text.Length - (end - start) + 1 ||
            after.Text[start] != ObjectMark || before.Text.AsSpan(start, end - start).Contains(ObjectMark) ||
            !before.Text.AsSpan(0, start).SequenceEqual(after.Text.AsSpan(0, start)) ||
            !before.Text.AsSpan(end).SequenceEqual(after.Text.AsSpan(start + 1)) ||
            images.ContainsValue(pastedImage))
        {
            Clear();
            return;
        }
        Shift(start, end, 1);
        images.Add(start, pastedImage);
    }
}
