using Microsoft.Win32;
using System.Windows;
using System.Windows.Controls;

namespace InputLink;

public partial class SettingsWindow : Window
{
    private readonly Preferences prefs;
    private readonly Updates updates;
    internal SettingsWindow(Preferences settings, Updates feed)
    {
        InitializeComponent();
        prefs = settings;
        updates = feed;
        Mirror.IsChecked = settings.Mirror;
        Reconnect.IsChecked = settings.Reconnect;
        Files.IsChecked = settings.ReceiveFiles;
        ChatFiles.IsChecked = settings.ChatAttachments;
        SizeSlider.Value = settings.Size;
        Mode.SelectedIndex = settings.UpdateMode;
        updates.Changed += RefreshVersion;
        Closed += (_, _) =>
        {
            updates.Changed -= RefreshVersion;
            prefs.Mirror = Mirror.IsChecked == true;
            prefs.Reconnect = Reconnect.IsChecked == true;
            prefs.ReceiveFiles = Files.IsChecked == true;
            prefs.ChatAttachments = ChatFiles.IsChecked == true;
            prefs.Size = (int)SizeSlider.Value;
            prefs.UpdateMode = Mode.SelectedIndex;
            prefs.Save();
        };
        RefreshVersion();
        Devices();
    }

    private void RefreshVersion()
    {
        Versions.Text = $"当前版本   v{Updates.Current}        最新版本   " + (updates.Latest == null ? "待检查" : $"v{updates.Latest}");
        Notes.Text = updates.Status;
        Check.IsEnabled = !updates.Busy;
        Download.IsEnabled = !updates.Busy && updates.Available;
        Download.Content = updates.Local == null ? "下载新版" : "另存新版";
    }
    private void Devices()
    {
        DeviceList.Children.Clear();
        if (prefs.Trusted.Count == 0) DeviceList.Children.Add(new TextBlock { Text = "还没有绑定设备", Style = (Style)FindResource("Hint") });
        foreach (var peer in prefs.Trusted)
        {
            var row = new DockPanel { Margin = new Thickness(0, 6, 0, 2) };
            var forget = new Button { Content = "解除绑定", Foreground = System.Windows.Media.Brushes.Firebrick, Background = System.Windows.Media.Brushes.Transparent };
            forget.Click += (_, _) =>
            {
                if (MessageBox.Show(this, "下次连接需要重新核对数字。确定要解除绑定吗？", peer.Name,
                    MessageBoxButton.OKCancel, MessageBoxImage.Question) != MessageBoxResult.OK) return;
                prefs.Trusted.Remove(peer);
                if (prefs.Last == peer.Id) prefs.Last = "";
                prefs.Save();
                Devices();
            };
            DockPanel.SetDock(forget, Dock.Right);
            row.Children.Add(forget);
            row.Children.Add(new TextBlock { Text = peer.Name + "    " + peer.Id[..8],
                VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis });
            DeviceList.Children.Add(row);
        }
    }
    private void Done(object sender, RoutedEventArgs e) => Close();
    private void Notices(object sender, RoutedEventArgs e)
    {
        var body = new StringBuilder();
        foreach (string name in new[] { "InputLink.Notices", "InputLink.RuntimeNotices" })
        {
            using var stream = typeof(SettingsWindow).Assembly.GetManifestResourceStream(name);
            if (stream == null) continue;
            using var reader = new StreamReader(stream);
            body.AppendLine(reader.ReadToEnd());
        }
        new Window { Owner = this, Title = "开源软件许可", Width = 660, Height = 500,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            Content = new TextBox { IsReadOnly = true, Padding = new Thickness(18), Text = body.ToString(),
                VerticalScrollBarVisibility = ScrollBarVisibility.Auto, TextWrapping = TextWrapping.Wrap }
        }.ShowDialog();
    }
    private async void CheckClick(object sender, RoutedEventArgs e) => await updates.Check(Mode.SelectedIndex == 2);
    private async void DownloadClick(object sender, RoutedEventArgs e)
    {
        if (updates.Local == null) await updates.Check(true);
        if (updates.Local == null || !IsVisible) return;
        var picker = new SaveFileDialog { FileName = Path.GetFileName(updates.Local), Filter = "InputLink|*.exe" };
        if (picker.ShowDialog(this) != true) return;
        try { await updates.Save(picker.FileName); Notes.Text = "已保存。关闭旧版后即可打开新版。"; }
        catch (Exception) { Notes.Text = "保存失败，请检查文件后重试。"; }
    }
}
