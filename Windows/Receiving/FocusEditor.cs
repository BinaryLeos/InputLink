using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Windows.Automation;

namespace InputLink;

internal sealed record TargetInfo(string Key, string Kind, bool Multiline, TextSnapshot? Snapshot,
    bool Chat = false, bool Mixed = false, bool ShiftEnter = false)
{
    internal bool Secret => Kind is "password" or "pin";
    // Local only. A lock or reconnect must renew even an identical editing ticket.
    internal int? SecretGeneration { get; init; }
}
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
        bool Native, bool Rich, AutomationEdit? Box = null, bool Chat = false);

    public void Dispose() { disposed = true; mirrorKey = null; selection = null; }

    internal static string Normalize(string text) => text.Replace("\r\n", "\n").Replace('\r', '\n');

    private static bool Unavailable(Exception ex) => ex is InvalidOperationException or ArgumentException
        or ElementNotAvailableException or ElementNotEnabledException or COMException or Win32Exception
        or UnauthorizedAccessException or NotSupportedException or TimeoutException;

    internal static bool AllowedEditor(string process) => ShortcutFocus.AllowedProcess(process) &&
        process.ToLowerInvariant() is not ("shellexperiencehost" or "startmenuexperiencehost" or "searchhost" or "explorer");

    private Field? Find(bool secretOnly = false)
    {
        if (Stopped || NativeEdit.Foreground() is not { } win || !NativeEdit.StandardUser(win.Pid)) return null;
        using var process = Process.GetProcessById(win.Pid);
        if (!AllowedEditor(process.ProcessName) || secretOnly && !ShortcutFocus.InteractiveWindow(win, process)) return null;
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
        if (info.IsPassword)
        {
            // Only ask for the writable flag, never Value or any text pattern.
            // An unsupported flag cannot establish a writable password control.
            if (secretOnly && (info.ControlType != ControlType.Edit ||
                box.GetCurrentPropertyValue(ValuePattern.IsReadOnlyProperty, true) is not false)) return null;
            return new Field(win, id + "/password", "password", false, false, false);
        }
        if (secretOnly) return null;
        if (box.TryGetCurrentPattern(ValuePattern.Pattern, out var vp))
        {
            if (((ValuePattern)vp).Current.IsReadOnly) return null;
        }
        else if (!box.TryGetCurrentPattern(TextPattern.Pattern, out var tp) ||
            ((TextPattern)tp).DocumentRange.GetAttributeValue(TextPattern.IsReadOnlyAttribute) is not false)
            return null;

        // Never use a browser's containing Document as the scope for a snapshot.
        bool chat = info.ControlType == ControlType.Edit &&
            IsChat(process.ProcessName, info.FrameworkId, info.ClassName);
        var edit = info.ControlType == ControlType.Edit
            ? new AutomationEdit(box, vp as ValuePattern, info.FrameworkId, info.ClassName, chat) : null;
        return new Field(win, id + (chat ? "/chat" : "/text"), "text", chat || edit?.Multiline == true,
            false, false, edit, chat);
    }

    // In these apps the search field and composer may share one HWND.
    internal static bool IsChat(string process, string framework, string cls) =>
        process.ToLowerInvariant() switch
        {
            "weixin" or "wechat" => framework == "Qt" &&
                cls is "mmui::ChatInputField" or "ChatInputField",
            "codex" or "chatgpt" => framework == "Chrome" &&
                cls.Split(' ').Contains("ProseMirror", StringComparer.Ordinal),
            _ => false
        };

    internal bool ChatFocused(string key)
    {
        try { return Find() is { Chat: true, Kind: "text" } field && field.Key == key && Current(field); }
        catch (Exception ex) when (Unavailable(ex)) { return false; }
    }

    private bool Unchanged(Field field, TextSnapshot snapshot) =>
        Current(field) && field.Box?.Read() is { } text && text.Text == snapshot.Text &&
        text.Anchor == Math.Min(snapshot.Anchor, snapshot.Head) &&
        text.Head == Math.Max(snapshot.Anchor, snapshot.Head);

    internal PastedImage.Pin[]? PinnedKeys(string key)
    {
        try
        {
            if (Find() is not { Chat: true, Box: { Mixed: false } box } field ||
                field.Key != key || !Current(field)) return null;
            var keys = PinnedBounds.Entries(box.Element, out bool incomplete)
                .Select(entry => new PastedImage.Pin(entry.Key, entry.ChildKey)).ToArray();
            return !incomplete && Current(field) ? keys : null;
        }
        catch (Exception ex) when (Unavailable(ex)) { return null; }
    }

    // Only a user request, scoped to an exact editor and strip, may move
    // this horizontal group. Never scroll an ancestor, focus a button or
    // issue input events. A subsequent capture must independently verify it.
    internal bool Reveal(TargetInfo target, PastedImage.Pin[] strip, int index, Func<bool> live)
    {
        if (!live() || index < 0 || index >= strip.Length ||
            target is not { Chat: true, Mixed: false, Kind: "text", Snapshot: { } snapshot } ||
            Find() is not { Chat: true, Box: { Mixed: false } box } field || field.Key != target.Key ||
            !Unchanged(field, snapshot)) return false;
        var element = box.Element;
        var visible = PinnedBounds.Entries(element, out _, out var now, index, out var destination);
        if (now == null || !now.SequenceEqual(strip) || !live()) return false;
        var pin = strip[index];
        if (visible.Any(p => p.Key == pin.Button && p.ChildKey == pin.Child)) return true;
        if (destination == null || !PinnedBounds.HorizontalGroup(destination.Group, field.Window.Pid) ||
            destination.Group.Current.BoundingRectangle != destination.Viewport) return false;
        var scroll = (ScrollPattern)destination.Group.GetCurrentPattern(ScrollPattern.Pattern);
        double current = scroll.Current.HorizontalScrollPercent;
        var percent = PinnedBounds.ScrollPercent(destination.Viewport, destination.Target, current,
            scroll.Current.HorizontalViewSize);
        if (percent == null || !live() || !Unchanged(field, snapshot) ||
            !VisibleTile.Unobscured(field.Window.Foreground, destination.Viewport) ||
            scroll.Current.HorizontalScrollPercent != current || !live()) return false;
        scroll.SetScrollPercent(percent.Value, ScrollPattern.NoScroll);
        return true;
    }

    // A failed render is different from a confirmed empty composer. One
    // unavailable object must not discard every other visible attachment.
    internal DraftImages.Tile[]? Previews(TargetInfo target, Func<bool> live,
        DraftImages.Tile[]? retained = null, bool independent = false, DraftImages.PinnedCache? cache = null,
        Dictionary<string, DraftImages.Raster>? upload = null, PastedImage.Pin? preferred = null)
    {
        PinnedPartial = false;
        VerifiedStrip = null;
        if (!live() || target is not { Chat: true, Kind: "text", Snapshot: { } snapshot } ||
            Find() is not { Chat: true, Box: { } box } field || field.Key != target.Key ||
            box.Mixed != target.Mixed) return null;
        var element = box.Element;
        var view = element.Current.BoundingRectangle;
        // Text changes need not invalidate an independent strip. Still
        // require a complete, readable and focused editor on both sides.
        bool Same() => live() && (independent && !box.Mixed
            ? Current(field) && box.Read() is { } latest && latest.Valid()
            : Unchanged(field, snapshot) && view == element.Current.BoundingRectangle);
        if (!Same()) return null;
        var parts = new List<DraftImages.Tile>();
        int remaining = DraftImages.ByteLimit;
        if (box.Mixed)
        {
            var bounds = InlineBounds.Find(element, snapshot);
            if (bounds.Count == 0 || !Same()) return null;
            foreach (var (position, rect) in bounds)
            {
                if (!live() || Stopped) return null;
                var data = VisibleTile.Read(field.Window.Foreground, rect);
                if (data == null || data.Length > remaining) continue;
                parts.Add(new DraftImages.Tile(position, data, "", false, true));
                remaining -= data.Length;
            }
            if (!Same() || parts.Count == 0) return null;
            var confirm = InlineBounds.Find(element, snapshot);
            parts.RemoveAll(t => !confirm.Contains(bounds.First(b => b.Position == t.Position)));
            return parts.Count == 0 || !Same() ? null : parts.ToArray();
        }
        bool paging = cache?.PinnedStrip == true;
        var before = PinnedBounds.Entries(element, out bool incomplete, out var allBefore, -1, out _, paging);
        var entries = PinnedBounds.Page(before, paging ? preferred : null);
        if (!live() || Stopped || incomplete && entries.Length == 0 &&
            (!paging || allBefore == null)) return null;
        var composer = independent ? cache?.Composer(field.Key) : null;
        bool bySource = composer != null && cache!.SourceIdentity;
        var alignment = composer == null || bySource ? null :
            entries.Select(p => cache!.Reference(composer, p.Key, p.ChildKey)).ToArray();
        // Read the source independently of the pixels used for the thumbnail.
        // A missing source makes this row display-only until a fresh scan.
        PinnedSource? ReadSource(PinnedBounds.Entry pin) =>
            PinnedSource.Read(field.Window.Foreground, field.Window.Pid, pin.Bounds, live);
        var sources = bySource ? entries.Select(ReadSource).ToArray() : null;
        var pixels = VisibleTile.ReadBatch(field.Window.Foreground, entries.Select(p => p.Bounds).ToArray(), live, alignment);
        if (!live() || Stopped) return null;
        var check = PinnedBounds.Entries(element, out bool uncertain, out var allAfter, -1, out _, paging);
        if (entries.Length == 0)
        {
            if (check.Count != 0 || !Same()) return null;
            if (paging && bySource && allBefore != null && allAfter != null &&
                allBefore.SequenceEqual(allAfter))
            {
                VerifiedStrip = allBefore;
                PinnedPartial = incomplete || uncertain || allBefore.Length > 0;
                return [];
            }
            return !uncertain ? [] : null;
        }
        for (int i = 0; i < entries.Length; i++)
        {
            var pin = entries[i];
            var verified = check.SingleOrDefault(p => p.Key == pin.Key && p.Bounds == pin.Bounds &&
                p.ChildKey == pin.ChildKey);
            if (verified == null) continue;
            // Occlusion of one tile must not prevent the other tiles from
            // arriving. Never reuse pixels by list index or across editors.
            var cached = !bySource && pixels[i] == null ? DraftImages.Retained(retained, pin.Key, pin.ChildKey) : null;
            var data = pixels[i] ?? cached?.Data;
            if (data == null || data.Length > remaining) continue;
            bool preview = false;
            try { preview = DraftViewer.CanOpen(verified.Button); }
            catch (Exception ex) when (Unavailable(ex)) { }
            var source = sources?[i];
            if (source != null && ReadSource(verified)?.Key != source.Key) source = null;
            parts.Add(cached ?? new DraftImages.Tile(-1, data, pin.Key, verified.Remove != null,
                preview || source?.Complete != null, alignment?[i].Found)
                { ChildKey = pin.ChildKey, BySource = bySource, Source = source });
            remaining -= data.Length;
        }
        if (!Same()) return null;
        // The strip supplies control identity only. No extra UIA search or
        // content read for clipped neighbours is needed to detect collisions.
        if (bySource && cache!.DiskCache && allBefore != null && allAfter != null && allBefore.SequenceEqual(allAfter))
            VerifiedStrip = allBefore;
        if (composer != null && alignment != null)
        {
            for (int i = 0; i < parts.Count; i++)
            {
                var part = parts[i];
                int index = Array.FindIndex(entries, p => p.Key == part.Key);
                var entry = entries[index];
                // A retained tile has no new sample. Preserve its confirmed
                // render ID rather than replacing it with an empty match.
                if (pixels[index] == null) continue;
                string? render = cache!.Render(composer, entry.Key, entry.ChildKey, alignment[index].Capture, live,
                    display: part);
                if (upload != null && alignment[index].Capture is { } capture) upload[entry.Key] = capture;
                parts[i] = part with { RenderId = render };
            }
        }
        // Count only controls verified on both sides of the capture. A
        // missing, moving or covered button is not evidence of deletion.
        PinnedPartial = incomplete || uncertain || parts.Count != before.Count || parts.Count != check.Count ||
            bySource && parts.Any(t => t.Source == null) ||
            pixels.Any(p => p == null) || !entries.Select(p => p.Key).SequenceEqual(check.Select(p => p.Key));
        return parts.Count > 0 ? parts.ToArray() : null;
    }

    internal bool PinnedPartial { get; private set; }
    internal PastedImage.Pin[]? VerifiedStrip { get; private set; }

    internal string? PreservedEditorKey { get; private set; }

    internal (string Status, byte[]? Data) Image(TargetInfo target, DraftImages.Tile tile, bool remove, Func<bool> live,
        DraftImages.PinnedCache? cache = null)
    {
        PreservedEditorKey = null;
        if (!live() || target is not { Chat: true, Kind: "text", Snapshot: { } snapshot } ||
            Find() is not { Chat: true, Box: { } box } field || field.Key != target.Key ||
            box.Mixed != target.Mixed || !Unchanged(field, snapshot)) return ("changed", null);
        nint window = field.Window.Foreground;
        var element = box.Element;
        if (box.Mixed)
        {
            var hit = InlineBounds.Find(element, snapshot).SingleOrDefault(p => p.Position == tile.Position);
            if (remove || hit.Bounds.Width <= 0 || !live() || !Unchanged(field, snapshot) ||
                VisibleTile.Read(window, hit.Bounds) is not { } pixels || !pixels.SequenceEqual(tile.Data))
                return ("changed", null);
            var photo = SelectedPicture.Copy(box, snapshot, tile, field.Window.Pid, () => Current(field), live);
            return photo != null && live() && Unchanged(field, snapshot) ? ("preview", photo) : ("failed", null);
        }
        var entries = PinnedBounds.Entries(element);
        var pin = entries.SingleOrDefault(x => x.Key == tile.Key);
        if (pin == null || !live() || tile.Position != -1 ||
            tile.ChildKey.Length > 0 && tile.ChildKey != pin.ChildKey) return ("changed", null);
        bool SameSource(PinnedBounds.Entry button) =>
            tile.Source != null && button.Key == tile.Key && button.ChildKey == tile.ChildKey &&
            live() && VisibleTile.Unobscured(window, button.Bounds) &&
            PinnedSource.Read(window, field.Window.Pid, button.Bounds, live)?.Key == tile.Source.Key;
        bool Matches(PinnedBounds.Entry button, bool sample, out DraftImages.Raster? raster)
        {
            if (tile.BySource) { raster = null; return SameSource(button); }
            DraftImages.Alignment[]? alignment = tile.Pixels == null ? null : [new(tile.Pixels) { Sample = sample }];
            var data = VisibleTile.ReadBatch(window, [button.Bounds], live, alignment)[0];
            raster = data == null ? null : alignment?[0].Capture;
            return SamePhoto(tile, button.Key, data, alignment?[0]);
        }
        if (!Matches(pin, !remove && cache?.SourceCache == true, out var opened) ||
            !Unchanged(field, snapshot) || !live()) return ("changed", null);
        if (remove)
        {
            bool ok = DraftViewer.Remove(window, element, pin, entries.Select(x => x.Key).ToArray(), live,
                tile.BySource ? SameSource : null, tile.BySource ? button =>
                    PinnedSource.Read(window, field.Window.Pid, button.Bounds, live)?.Key ?? "" : null);
            if (ok && !tile.BySource && cache != null) cache.Removed(cache.Composer(field.Key), tile);
            return (ok ? "removed" : "failed", null);
        }
        if (tile.BySource && tile.Source?.Complete is { } bytes &&
            ClipboardImage.Decode(bytes) is { } full && VisibleTile.Encode(full, detail: true) is { } jpeg)
        {
            return SameSource(pin) && Unchanged(field, snapshot) && live() ?
                ("preview", jpeg) : ("changed", null);
        }
        var editorId = element.GetRuntimeId();
        var detail = DraftViewer.Open(window, element, pin, live);
        // SetFocus is asynchronous. Probing once during the transition can
        // revoke the phone's entire strip immediately after a good result.
        // Wait for the actual editor, even on a failed read. Never take focus
        // here or accept a different editor with matching bounds.
        long start = Stopwatch.GetTimestamp();
        while (live() && !Stopped && Stopwatch.GetElapsedTime(start).TotalMilliseconds < 650)
        {
            Thread.Sleep(45);
            try
            {
                if (!live() || NativeEdit.Foreground() is not { } front ||
                    front.Foreground != window || front.Pid != field.Window.Pid) break;
                var restored = Find();
                if (restored == null) continue;
                if (restored.Window != front || !restored.Chat || restored.Kind != "text" ||
                    restored.Box is not { Mixed: false } ready) break;
                bool changedChild = restored.Key != field.Key;
                if (changedChild && (entries.Count > 8 || editorId.Length == 0 ||
                    !editorId.SequenceEqual(ready.Element.GetRuntimeId()))) break;
                if (ready.Read() is not { } after || !after.Valid()) continue;
                if (after.Text != snapshot.Text || detail == null) break;
                var buttons = PinnedBounds.Entries(ready.Element);
                // Chromium can restore the exact same composer through a
                // different child HWND. Only finish this already authorized
                // read if every button ID is still present in order and the
                // requested image is verified below. A hovered sibling's
                // color does not identify this image. All tickets are renewed.
                if (changedChild && !SameStrip(entries.Select(p => p.Key).ToArray(),
                    buttons.Select(p => p.Key).ToArray())) continue;
                var button = buttons.SingleOrDefault(p => p.Key == pin.Key);
                if (button == null || button.ChildKey != pin.ChildKey || !Current(restored) || !live()) continue;
                // The image has already been read under an exact authorization.
                // Closing the modal can repaint just a few antialiased pixels.
                // Only re-check a known fixed reference here; never learn a
                // new rendering or relax the precondition for open or remove.
                bool compare = !tile.BySource && tile.RenderId != null && cache != null && pin.ChildKey.Length != 0;
                bool exact = Matches(button, compare, out var raster);
                if (!exact && (!compare || cache!.Render(cache.Composer(restored.Key), button.Key, button.ChildKey,
                    raster, live, remember: false) != tile.RenderId)) continue;
                if (changedChild || !exact)
                {
                    var verify = PinnedBounds.Entries(ready.Element);
                    if (!buttons.Select(p => (p.Key, p.Bounds)).SequenceEqual(verify.Select(p => (p.Key, p.Bounds))) ||
                        !verify.Any(p => p.Key == pin.Key && p.ChildKey == pin.ChildKey) ||
                        !Unchanged(restored, after) || !live()) continue;
                    if (changedChild) PreservedEditorKey = restored.Key;
                }
                else if (!Current(restored) || !live()) continue;
                if (!tile.BySource) cache?.Viewed(cache.Composer(restored.Key), tile, opened, live);
                return ("preview", detail);
            }
            catch (Exception ex) when (Unavailable(ex)) { }
        }
        return ("failed", null);
    }

    internal static bool SameStrip(string[] before, string[] after) =>
        before.Length is > 0 and <= 8 && before.Distinct().Count() == before.Length && before.SequenceEqual(after);

    internal static bool SamePhoto(DraftImages.Tile tile, string key, byte[]? data, DraftImages.Alignment? alignment) =>
        tile.Key == key && data is { Length: > 0 } && tile.Data.AsSpan().SequenceEqual(data) &&
        (tile.Pixels == null || alignment is { Exact: true } && tile.Pixels == alignment.Found);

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

    internal TargetInfo? ProbeSecret(int generation)
    {
        try
        {
            if (Find(secretOnly: true) is not { Kind: "password" or "pin" } field ||
                Stopped || NativeEdit.Foreground() != field.Window) return null;
            return new TargetInfo(field.Key, field.Kind, false, null) { SecretGeneration = generation };
        }
        catch (Exception ex) when (Unavailable(ex)) { return null; }
    }

    internal bool ProbeUnavailable { get; private set; }
    public TargetInfo? Probe(bool mirror)
    {
        ProbeUnavailable = true;
        mirrorKey = null;
        try
        {
            var field = Find();
            if (field == null) { ProbeUnavailable = false; selection = null; return null; }
            TextSnapshot? value = null;
            if (mirror && field.Kind is not ("password" or "pin") && Current(field))
            {
                TextSnapshot? raw;
                try
                {
                    raw = field.Native ? NativeEdit.Snapshot(field.Window.Handle, field.Rich)
                        : field.Box?.Read();
                }
                catch (Exception ex) when (Unavailable(ex)) { raw = null; }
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
            ProbeUnavailable = false;
            if (value != null) mirrorKey = field.Key;
            selection = value == null ? null : (field.Key, value.Anchor, value.Head);
            bool multi = field.Multiline || field.Box != null && value?.Text.Contains('\n') == true;
            return new TargetInfo(field.Key, field.Kind, multi, value, field.Chat, field.Box?.Mixed == true,
                field is { Native: false, Kind: "text", Box.Multiline: true });
        }
        catch (Exception ex) when (Unavailable(ex)) { selection = null; return null; }
    }

    // Observe the result of one Shift+Enter. Do not repair a mismatch by
    // selecting, typing or pressing a key again.
    internal bool ConfirmLine(string key, TextSnapshot expected, Func<bool> live)
    {
        selection = null;
        try
        {
            return live() && Find() is { Kind: "text", Box: { Multiline: true } box } field &&
                field.Key == key && box.Matches(expected.Text, expected.Anchor, expected.Head,
                    () => live() && Current(field)) && live() && Current(field);
        }
        catch (Exception ex) when (Unavailable(ex)) { return false; }
    }

    public bool Apply(string key, TextSnapshot before, TextSnapshot after, Func<bool> live,
        Func<string, Func<bool>, bool>? paste = null)
    {
        try
        {
            if (!live() || key != mirrorKey || !after.Valid() || after.Text.Contains('\r') ||
                Probe(true) is not { Snapshot: { } observed } target ||
                target.Key != key || observed != before || Find() is not { } field || field.Key != key ||
                field.Kind is "password" or "pin" || !Current(field) || !live()) return false;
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
                        if (!live() || !NativeEdit.Select(hwnd, field.Rich, before.Text, start, end) || !Current(field))
                            return false;
                        var selected = NativeEdit.Snapshot(hwnd, field.Rich);
                        if (selected != new TextSnapshot(before.Text, start, end)) return false;
                    }
                    if (!Current(field) || !live() || !NativeEdit.Replace(hwnd, insert)) return false;
                }
                if (!Current(field) || !live() ||
                    !NativeEdit.Select(hwnd, field.Rich, after.Text, after.Anchor, after.Head)) return false;
                NativeEdit.Scroll(hwnd);
            }
            else if (field.Box is not { } box || !box.Write(before, after, () => Current(field) && live(), paste)) return false;

            selection = (key, after.Anchor, after.Head);
            return Probe(true) is { } result && result.Key == key && result.Snapshot == after;
        }
        catch (Exception ex) when (Unavailable(ex)) { return false; }
    }

    public bool Edit(string key, string kind, string text, int count, bool select, Func<bool> live,
        Func<string, Func<bool>, bool>? paste = null)
    {
        try
        {
            if (!live() || Find() is not { } field || field.Key != key) return false;
            bool Ready() => Current(field) && live();
            selection = null;
            if (kind is "commit" or "paste")
            {
                if (count != 1 || select || text.Length == 0 || !text.Fits()) return false;
                text = Normalize(text);
                if (!field.Multiline && text.Contains('\n')) return false;
                if (kind == "paste" && paste != null && field is { Kind: "text", Box.Multiline: true })
                    return paste(text, Ready);
                return field.Native
                    ? Ready() && NativeEdit.Replace(field.Window.Handle, text)
                    : NativeEdit.Type(text, Ready);
            }
            if (text.Length != 0) return false;
            if (!field.Multiline && kind is "up" or "down" &&
                (mirrorKey != key || Probe(true) is not { Multiline: true } target || target.Key != key))
                return false;
            return NativeEdit.Navigate(kind, count, select, Ready);
        }
        catch (Exception ex) when (Unavailable(ex)) { return false; }
    }
}
