using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using Microsoft.Win32;

namespace InputLink;

public partial class MainWindow : Window
{
    private readonly Preferences prefs = Preferences.Load();
    private readonly LinkHost host;
    private readonly Updates updates;
    private InputSession Input => host.Input;
    private readonly DispatcherTimer clock = new() { Interval = TimeSpan.FromSeconds(1) };
    private static Visibility ShowIf(bool yes) => yes ? Visibility.Visible : Visibility.Collapsed;
    private int qrPort;
    private string? uri;
    private string? previousPeer;
    private ReceivedFile? received;
    private OutgoingFile? upload;
    private (string Id, string Key, string Path)? pending;
    private bool dialog, closed;
    private DateTime sweep = DateTime.MinValue;

    public MainWindow() : this(new Updates()) { }

    internal MainWindow(Updates feed)
    {
        updates = feed;
        InitializeComponent();
        host = new LinkHost(prefs);
        host.Changed += Render;
        host.DesktopChanged += RenderDesktop;
        host.TargetStatus += status => ReceiveTitle.Text = status;
        host.FileArrived += file => { received = file; Notify("已收到 " + file.Name + "。如未显示，请拖入消息框或另存。"); };
        host.FileReply += HandleFile;
        Input.Changed += RenderInput;
        Version.Text = "Windows  ·  v" + Updates.Current;
        InitEditor();
        Loaded += (_, _) =>
        {
            host.Enter(prefs.Receiving, prefs.Receiving && prefs.ReceivePaused);
            host.SetForeground(IsActive);
            clock.Start();
        };
        Activated += (_, _) => { if (!dialog && !closed) host.SetForeground(true); };
        Deactivated += (_, _) =>
        {
            StopUpload();
            host.SetForeground(false);
        };
        Closed += (_, _) =>
        {
            closed = true;
            clock.Stop();
            StopUpload();
            host.Dispose();
            DraftFiles.Clean(all: true);
        };
        clock.Tick += (_, _) =>
        {
            if (DateTime.UtcNow >= sweep)
            {
                sweep = DateTime.UtcNow.AddMinutes(1);
                _ = Task.Run(() => DraftFiles.Clean());
            }
            if (received?.Expiry <= DateTime.UtcNow) { received = null; Notify("附件已过期"); }
            if (upload?.Expired == true) { StopUpload(); Notify("传输超时，请重新选择"); }
        };
    }

    // Another device may connect while the settings dialog is open.
    internal bool CanRestart => !closed && !host.Busy && host.Connected == null &&
        received == null && upload == null && pending == null;

    private void Notify(string text)
    {
        Info.Text = text;
        Banner.Visibility = ShowIf(text.Length != 0);
        SaveButton.Visibility = ShowIf(received != null);
        DragButton.Visibility = ShowIf(received != null && DraftFiles.Allowed(received.Name));
    }

    private void Render()
    {
        bool rx = host.Receiving, online = host.Connected != null;
        if (host.Connected?.Id != previousPeer)
        {
            previousPeer = host.Connected?.Id;
            received = null;
            pending = null;
            StopUpload();
            Notify("");
        }
        Lamp.Fill = new SolidColorBrush(online ? Color.FromRgb(0, 153, 119) :
            host.Busy ? Color.FromRgb(237, 161, 46) : Color.FromRgb(140, 163, 188));
        Status.Text = online ? "已连接   " + host.Connected!.Name : host.Status;
        DisconnectButton.Visibility = ShowIf(host.Busy || rx && host.Port != 0);
        DisconnectButton.Content = online ? "断开" : host.Busy ? "取消连接" : "停止接收";
        SenderTab.Style = (Style)FindResource(rx ? "Quiet" : "Primary");
        ReceiverTab.Style = (Style)FindResource(rx ? "Primary" : "Quiet");
        Devices.Visibility = ShowIf(!rx && !online);
        Writing.Visibility = ShowIf(!rx && online);
        Receiving.Visibility = ShowIf(rx);
        RenderDesktop();
        Overlay.Visibility = ShowIf(host.Code != null);
        if (host.Code != null)
        {
            Digits.Text = host.Code;
            PairTitle.Text = "与 " + host.PairName + " 配对";
            if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
            Title = "等待核对配对数字 · InputLink";
        }
        else { Digits.Text = ""; Title = rx && online ? "正在接收 · InputLink" : "InputLink"; }
        Footer.Text = rx && online ? "接收已开启 · 关闭窗口可停止接收" : "局域网直连 · 加密传输";
        if (rx)
        {
            bool listen = host.Port != 0;
            PairArea.Visibility = ShowIf(!online && listen);
            ConnectedIcon.Visibility = ShowIf(online);
            Restart.Visibility = ShowIf(!listen);
            ReceiveTitle.Text = online ? "已连接，请切换到目标窗口" : listen ? "用手机控制鼠标和键盘" : "接收已停止";
            ReceiveHint.Text = online ? "新版手机在遥控页可移动和点击鼠标。点进输入框后自动切换到键盘，离开输入框后恢复鼠标。" +
                (prefs.Attachments ? " 收到附件后，请在发送前检查草稿。" : " 附件接收已关闭，可在设置中开启。")
                : listen ? "在手机上选择「输入端」，选择这台电脑或扫描右侧二维码。配对后手机可控制鼠标和键盘，请只连接可信设备，核对两端的六位数字。"
                : "重新开始接收后，已绑定的设备可以再次连接。";
            Privacy.Text = prefs.Mirror ? "同步已开启。双方允许时，会把当前输入框的正文和选区共享给已配对设备。密码框只接收新输入。"
                : "文字同步已关闭。只接收新输入。实时桌面单独授权，画面可能显示已有文字。";
            if (qrPort != host.Port)
            {
                qrPort = host.Port;
                Addresses.ItemsSource = Pairing.Addresses();
                Addresses.SelectedIndex = 0;
                RefreshQr();
            }
        }
        else if (!online) ListPeers();
    }

    private void RenderDesktop()
    {
        var desktop = host.Desktop;
        DesktopPanel.Visibility = ShowIf(desktop != null);
        if (desktop == null) return;
        DesktopButton.Content = desktop.Enabled ? "停止共享" : "允许共享";
        DesktopTitle.Text = desktop.Streaming ? "正在共享实时桌面" :
            desktop.Enabled ? "横屏实时桌面 · 已允许" : "横屏实时桌面";
        DesktopHint.Text = desktop.Enabled
            ? "仅本次连接有效。手机横屏操控时可看到所选屏幕上的窗口和通知。检测到输入框时自动暂停。"
            : "仅本次连接有效。手机横屏操控时可看到此窗口所在屏幕的全部内容，包括通知。多屏时请先把此窗口移到要共享的屏幕。";
    }

    private void ToggleDesktop(object sender, RoutedEventArgs args)
    {
        var desktop = host.Desktop;
        if (desktop == null) return;
        if (desktop.Enabled) { desktop.Configure(null); return; }
        nint window = new System.Windows.Interop.WindowInteropHelper(this).Handle;
        if (NativeEdit.WindowScreen(window) is not { } screen ||
            DesktopCapture.DisplayId(screen) is not { } device)
        {
            DesktopHint.Text = "无法确认显示器或桌面已锁定。请解锁后重试。";
            return;
        }
        desktop.Configure(new(screen, device));
    }

    private void ListPeers()
    {
        PeerList.Children.Clear();
        foreach (var peer in host.Peers)
        {
            var row = new DockPanel { Margin = new Thickness(0, 5, 9, 13) };
            var button = new Button { Content = "连接", IsEnabled = !host.Busy && LinkHost.Dialable(peer),
                VerticalAlignment = VerticalAlignment.Center };
            button.Click += (_, _) => { Notify(""); host.Connect(peer); };
            DockPanel.SetDock(button, Dock.Right);
            row.Children.Add(button);
            var label = new StackPanel { Margin = new Thickness(0, 0, 8, 0) };
            label.Children.Add(new TextBlock { Text = peer.Name, FontSize = 16, FontWeight = FontWeights.SemiBold,
                TextTrimming = TextTrimming.CharacterEllipsis });
            bool trusted = prefs.Trusted.Any(x => x.Id == peer.Id);
            string hint = host.Nearby(peer) ? "附近" : LinkHost.Dialable(peer) ? "上次地址" : "请先在对端开启接收";
            label.Children.Add(new TextBlock { Text = (trusted ? "已配对  ·  " : "") + hint + "   " + peer.Host,
                Style = (Style)FindResource("Hint") });
            row.Children.Add(label);
            PeerList.Children.Add(row);
        }
        Empty.Visibility = ShowIf(PeerList.Children.Count == 0);
    }

    private void RefreshQr()
    {
        uri = Addresses.SelectedItem is string address ? Pairing.UriFor(host.Id, address, host.Port) : null;
        QrImage.Source = uri == null ? null : Pairing.Qr(uri);
        CopyButton.IsEnabled = uri != null;
        if (uri == null && host.Port > 0) ReceiveHint.Text = "未找到可用的局域网 IPv4 地址。请连接局域网后重新开始接收。";
    }
    private void AddressChanged(object sender, SelectionChangedEventArgs e) => RefreshQr();
    private void CopyLink(object sender, RoutedEventArgs e)
    {
        if (uri == null) return;
        try { Clipboard.SetText(uri); Notify("已复制配对链接"); }
        catch (Exception) { Notify("剪贴板正被占用，请重试"); }
    }
    private void Switch(bool rx)
    {
        if (host.Receiving == rx) return;
        Notify("");
        host.Enter(rx);
        host.SetForeground(IsActive);
    }
    private void SenderClick(object sender, RoutedEventArgs e) => Switch(false);
    private void ReceiverClick(object sender, RoutedEventArgs e) => Switch(true);
    private void Refresh(object sender, RoutedEventArgs e) { if (!host.Busy) { Notify(""); host.Enter(false); } }
    private void RestartReceive(object sender, RoutedEventArgs e) => host.Enter(true);
    private void Disconnect(object sender, RoutedEventArgs e) => host.Disconnect();
    private void Reject(object sender, RoutedEventArgs e) => host.Confirm(false);
    private void Approve(object sender, RoutedEventArgs e) => host.Confirm(true);
    private void CloseBanner(object sender, RoutedEventArgs e) { received = null; Notify(""); }
    private void Connect(Peer? peer)
    {
        if (peer == null || peer.Id == host.Id) { Notify("请使用另一台设备的 InputLink 配对码"); return; }
        Notify("");
        host.Connect(peer);
    }
    private async void LoadQr(object sender, RoutedEventArgs e)
    {
        if (host.Busy) return;
        var file = new OpenFileDialog { Filter = "二维码图片|*.png;*.jpg;*.jpeg;*.bmp;*.webp" };
        if (file.ShowDialog(this) != true) return;
        string path = file.FileName;
        var found = await Task.Run(() => Pairing.FromImage(path));
        if (!closed && !host.Receiving && !host.Busy) Connect(found);
    }
    private void PasteLink(object sender, RoutedEventArgs e)
    {
        if (host.Busy) return;
        var input = new TextBox { Padding = new Thickness(8), FontSize = 14, MaxLength = 191, Margin = new Thickness(0,16,0,16) };
        var ok = new Button { Content = "连接", Style = (Style)FindResource("Primary"), IsDefault = true };
        var panel = new StackPanel { Margin = new Thickness(22) };
        panel.Children.Add(new TextBlock { Text = "粘贴接收端的 inputlink:// 配对链接", FontSize = 15 });
        panel.Children.Add(input);
        panel.Children.Add(ok);
        var prompt = new Window { Owner = this, Width = 456, SizeToContent = SizeToContent.Height, Content = panel,
            Title = "输入配对链接", WindowStartupLocation = WindowStartupLocation.CenterOwner, ResizeMode = ResizeMode.NoResize };
        prompt.Loaded += (_, _) => input.Focus();
        ok.Click += (_, _) => prompt.DialogResult = true;
        if (prompt.ShowDialog() == true) Connect(Pairing.Parse(input.Text.Trim()));
    }

    private void OpenSettings(object sender, RoutedEventArgs e)
    {
        bool wasMirror = prefs.Mirror;
        dialog = true;
        host.SetForeground(false);
        try
        {
            var settings = new SettingsWindow(prefs, updates) { Owner = this };
            settings.ShowDialog();
            if (closed || updates.Restarting) return;
            if (host.Receiving && wasMirror != prefs.Mirror
                || host.Connected != null && !prefs.Trusted.Any(p => p.Id == host.Connected.Id))
                host.Disconnect();
            else if (host.Receiving) host.UpdateAttachments();
            Render();
        }
        finally { dialog = false; if (!closed && !updates.Restarting) host.SetForeground(IsActive); }
    }

    private void ChooseFile(object sender, RoutedEventArgs e)
    {
        if (!Input.Ready || Input.FileKey == "" || host.Connected == null || upload != null) return;
        string peer = host.Connected.Id, field = Input.FileKey;
        var choose = new OpenFileDialog { Title = "选择图片或文件", Filter = "所有文件|*.*|图片|*.jpg;*.jpeg;*.png;*.webp;*.gif" };
        dialog = true;
        host.SetForeground(false);
        try
        {
            if (choose.ShowDialog(this) == true && host.Connected?.Id == peer)
                pending = (peer, field, choose.FileName);
        }
        finally { dialog = false; host.SetForeground(IsActive); }
    }
    private void CheckUpload()
    {
        if (upload != null && upload.Id != Input.Ticket) StopUpload();
        if (pending is not { } request) return;
        pending = null;
        if (host.Connected?.Id != request.Id || !Input.Ready || Input.FileKey != request.Key)
        { Notify("接收框已变化，请重新选择"); return; }
        try
        {
            upload = new OutgoingFile(Input, request.Path, host.Send);
            Notify("正在发送附件…");
        }
        catch (InvalidDataException ex) { Notify(ex.Message); }
        catch (Exception) { Notify("文件无法读取，请重新选择"); }
    }
    private async Task HandleFile(JsonElement message)
    {
        if (upload is not { } task) return;
        string? result;
        try { result = await task.HandleAsync(message); }
        catch (Exception) { task.Cancel(); result = "传输失败，请重新选择文件"; }
        if (upload != task || result == null) return;
        task.Dispose();
        upload = null;
        Notify(result);
        Attach.IsEnabled = Input.Ready && Input.FileKey != "";
    }
    private void StopUpload()
    {
        if (upload == null) return;
        upload.Cancel();
        upload = null;
        Notify("传输已暂停，请重新选择文件");
    }
    private void DragFile(object sender, MouseEventArgs e)
    {
        if (e.LeftButton != MouseButtonState.Pressed || received is not { } file) return;
        try
        {
            if (DraftFiles.Stage(file) is not { } path) { Notify("无法暂存，请使用另存为"); return; }
            var data = new DataObject(DataFormats.FileDrop, new[] { path });
            DragDrop.DoDragDrop(DragButton, data, DragDropEffects.Copy);
        }
        catch (Exception) { Notify("拖动失败，请使用另存为"); }
    }

    private async void SaveFile(object sender, RoutedEventArgs e)
    {
        if (received is not { } file) return;
        var picker = new SaveFileDialog { FileName = file.Name, Title = "保存收到的附件", OverwritePrompt = true };
        try
        {
            if (picker.ShowDialog(this) != true || received != file || file.Expiry <= DateTime.UtcNow) return;
            await File.WriteAllBytesAsync(picker.FileName, file.Data);
            if (received == file) { received = null; Notify("附件已保存"); }
        }
        catch (Exception) { Notify("未能保存附件，请更换位置"); }
    }
}
