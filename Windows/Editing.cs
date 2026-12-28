using System.Globalization;
using System.Windows;
using System.Windows.Input;
using System.Windows.Threading;

namespace InputLink;

public partial class MainWindow
{
    private bool rendering, composing, queued;
    private string segment = "";
    private int generation;

    internal void ApplyInputDisplay() => InputDisplay.Apply(Editor, FontFamily, prefs);

    private void InitEditor()
    {
        ApplyInputDisplay();
        DpiChanged += (_, e) => InputDisplay.Apply(Editor, FontFamily, prefs, e.NewDpi.PixelsPerDip);
        Editor.IsUndoEnabled = false; // A different target can never recover the prior field with Ctrl+Z.
        Editor.TextChanged += (_, _) => QueueEdit();
        Editor.SelectionChanged += (_, _) => QueueEdit();
        Editor.PreviewKeyDown += KeyPressed;
        TextCompositionManager.AddPreviewTextInputStartHandler(Editor, (_, _) => composing = true);
        TextCompositionManager.AddPreviewTextInputHandler(Editor, (_, _) => { composing = false; QueueEdit(); });
        Editor.LostKeyboardFocus += (_, _) => { composing = false; QueueEdit(); };
        Secret.PasswordChanged += (_, _) =>
        {
            if (rendering || !Input.Secret || !Input.Ready || !IsActive || Secret.Password.Length == 0) return;
            string committed = Secret.Password;
            Secret.Clear();
            Input.Edit("commit", committed);
        };
        Secret.PreviewKeyDown += KeyPressed;
    }
    private static string Normalize(string text) => text.Replace("\r\n", "\n").Replace('\r','\n');
    private static int WindowsOffset(string value, int index) => index + value.AsSpan(0, index).Count('\n');
    private void RenderInput()
    {
        if (closed) return;
        generation++;
        queued = composing = false;
        CheckUpload();
        bool ready = Input.Ready, secret = Input.Secret && ready;
        bool shared = Input.Snapshot != null;
        rendering = true;
        try
        {
            segment = "";
            Secret.Clear();
            Waiting.Visibility = ShowIf(!ready);
            WaitTip.Text = IsActive ? "请在接收端点进输入框，安卓端需展开 InputLink 接收栏" : "回到此窗口可继续输入";
            Editor.Visibility = ShowIf(ready && !secret);
            Secret.Visibility = ShowIf(secret);
            Mode.Text = !ready ? "输入已暂停" : secret ? "密码输入" : shared ? "同步编辑" : "本段输入";
            EditorTip.Text = secret ? "仅发送新输入，不显示原文" : shared ? "正文和选区同步到对端" : "仅发送新输入";
            // A mouse-up from the old field must not activate the new password prompt.
            if (SecretEnter.IsMouseCaptured) SecretEnter.ReleaseMouseCapture();
            if (SecretEscape.IsMouseCaptured) SecretEscape.ReleaseMouseCapture();
            SecretEnter.Visibility = SecretEscape.Visibility = ShowIf(Input.SecretKeys);
            Paste.Visibility = Attach.Visibility = ShowIf(!secret);
            EnterAction.Visibility = ShowIf(!secret || HasAction());
            EnterAction.Margin = new Thickness(Input.SecretKeys ? 8 : 0, 0, 0, 0);
            Paste.IsEnabled = ready && !secret;
            Attach.IsEnabled = ready && Input.FileKey != "" && upload == null;
            EnterAction.Content = Input.Action switch {
                "send" => "发送", "go" => "前往", "search" => "搜索", "done" => "完成",
                "next" => "下一项", "previous" => "上一项", _ => "换行"
            };
            EnterAction.IsEnabled = ready && (HasAction() || Input.Multiline && !secret);
            string next = Input.Snapshot?.Text ?? "";
            Editor.Text = next.Replace("\n", "\r\n");
            if (Input.Snapshot is { } state)
            {
                int a = WindowsOffset(next, state.Anchor), b = WindowsOffset(next, state.Head);
                Editor.Select(Math.Min(a,b), Math.Abs(b - a));
                if (Editor.GetLineIndexFromCharacterIndex(b) is int line && line >= 0)
                    Editor.ScrollToLine(line);
            }
            Position.Text = "";
            if (ready && !secret) UpdatePosition();
        }
        finally { rendering = false; }
        if (ready && IsActive && !dialog)
        {
            if (secret) Secret.Focus();
            else Editor.Focus();
        }
    }
    private bool HasAction() => Input.Action is "send" or "go" or "search" or "done" or "next" or "previous";
    private void UpdatePosition() => Position.Text = Editor.SelectionLength == 0 ?
        $"光标  {Editor.CaretIndex}" : $"已选  {Editor.SelectionLength}";

    private void QueueEdit()
    {
        if (queued || rendering || !Input.Ready || Input.Secret || !IsActive || closed) return;
        queued = true;
        int version = generation;
        Dispatcher.InvokeAsync(() =>
        {
            if (generation != version) return;
            queued = false;
            if (!composing) Flush();
        }, DispatcherPriority.Input);
    }

    private void Flush()
    {
        if (closed || !IsActive || !Input.Ready || Input.Secret || rendering || composing) return;
        string raw = Editor.Text, text = Normalize(raw);
        if (!text.Fits())
        {
            RenderInput();
            Notify("本次内容超过 256 KiB 或包含无效字符，已停止本次编辑");
            return;
        }
        UpdatePosition();
        if (Input.Snapshot is { } before)
        {
            int a = Normalize(raw[..Editor.SelectionStart]).Length;
            int b = Normalize(raw[..(Editor.SelectionStart + Editor.SelectionLength)]).Length;
            if (before.Text == text && a != b && before.Anchor == b) (a, b) = (b, a);
            if (!Input.Change(new(text, a, b))) RenderInput();
            return;
        }
        if (text == segment) return;
        // A partial field only has a trustworthy insertion point at its tail.
        if (text.StartsWith(segment, StringComparison.Ordinal))
            Input.Edit("commit", text[segment.Length..]);
        else if (segment.StartsWith(text, StringComparison.Ordinal))
        {
            int n = StringInfo.ParseCombiningCharacters(segment[text.Length..]).Length;
            while (n > 0) { int amount = Math.Min(256, n); if (!Input.Edit("backspace", count: amount)) break; n -= amount; }
        }
        else
        {
            rendering = true;
            Editor.Text = segment.Replace("\n","\r\n");
            Editor.CaretIndex = Editor.Text.Length;
            rendering = false;
            Notify("只能在本段末尾输入。请用方向键移动接收端光标");
            return;
        }
        segment = text;
    }

    private void KeyPressed(object sender, KeyEventArgs e)
    {
        if (!Input.Ready || composing || e.Key == Key.ImeProcessed) return;
        if (Input.SecretKeys && e.Key is Key.Enter or Key.Escape)
        {
            e.Handled = true;
            if (sender == Secret && !e.IsRepeat && Keyboard.Modifiers == ModifierKeys.None)
                SecretControl(e.Key == Key.Enter);
            return;
        }
        if (e.Key == Key.Enter)
        {
            e.Handled = true;
            Flush();
            Enter(Keyboard.Modifiers.HasFlag(ModifierKeys.Shift));
        }
        else if (Input.Snapshot == null)
        {
            if (e.Key == Key.Back && (Input.Secret || Editor.Text.Length == 0))
            {
                Input.Edit("backspace");
                e.Handled = true;
            }
            else if (e.Key is Key.Left or Key.Right or Key.Up or Key.Down)
            {
                e.Handled = true;
                Flush();
                if (!Input.Multiline && e.Key is Key.Up or Key.Down) return;
                Input.Edit(e.Key.ToString().ToLowerInvariant(), select: Keyboard.Modifiers.HasFlag(ModifierKeys.Shift));
                RenderInput();
            }
        }
    }

    private void SecretControl(bool enter)
    {
        if (closed || !IsActive || dialog || !Input.SecretKeys || composing || upload != null) return;
        Input.Edit(enter ? "enter" : "escape");
    }

    private void SecretClick(object sender, RoutedEventArgs e)
    {
        SecretControl(sender == SecretEnter);
        if (Input.SecretKeys) Secret.Focus();
    }

    private void Enter(bool shift)
    {
        if (!Input.Ready) return;
        if (!shift && HasAction()) Input.Edit("action", Input.Action);
        else if (Input.Multiline && !Input.Secret)
        {
            if (Input.Snapshot == null) Input.Edit("commit", "\n");
            else { Editor.SelectedText = "\r\n"; Editor.CaretIndex = Editor.SelectionStart + Editor.SelectionLength; Flush(); }
        }
    }
    private void EnterClick(object sender, RoutedEventArgs e) { Flush(); Enter(false); if (Input.Secret) Secret.Focus(); else Editor.Focus(); }
    private void PasteClick(object sender, RoutedEventArgs e)
    {
        if (!Input.Ready || Input.Secret) return;
        try
        {
            Editor.Focus();
            if (Input.Snapshot != null) Editor.Paste();
            else
            {
                string value = Normalize(Clipboard.GetText());
                if (value.Length > 0 && Input.Edit("paste", value)) RenderInput();
                else Notify("请复制不超过 256 KiB 的纯文本");
            }
        }
        catch (Exception) { Notify("无法读取剪贴板，请重试"); }
    }
}
