using System.ComponentModel;
using System.Diagnostics;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Shapes;

namespace InputLink;

public partial class SettingsWindow : Window
{
    private const string ProjectUrl = "https://github.com/BinaryLeos/InputLink";
    private readonly Preferences prefs;
    private readonly Updates updates;
    internal SettingsWindow(Preferences settings, Updates feed)
    {
        InitializeComponent();
        ProjectLink.Inlines.Add(ProjectUrl);
        prefs = settings;
        updates = feed;
        Mirror.IsChecked = settings.Mirror;
        Reconnect.IsChecked = settings.Reconnect;
        Files.IsChecked = settings.Attachments;
        // Viewing settings must preserve partial permissions from older versions.
        bool filesChanged = false;
        Files.Click += (_, _) => filesChanged = true;
        InitializePointer();
        SizeSlider.Value = settings.Size;
        SpacingSlider.Value = settings.LineSpacingPercent;
        SizeSlider.ValueChanged += (_, _) => UpdateDisplay();
        SpacingSlider.ValueChanged += (_, _) => UpdateDisplay();
        DpiChanged += (_, e) => InputDisplay.Apply(DisplayPreview, FontFamily, prefs, e.NewDpi.PixelsPerDip);
        UpdateDisplay();
        updates.Changed += RefreshVersion;
        Closed += (_, _) =>
        {
            updates.Changed -= RefreshVersion;
            prefs.Mirror = Mirror.IsChecked == true;
            prefs.Reconnect = Reconnect.IsChecked == true;
            if (filesChanged && Files.IsChecked is bool enabled)
                prefs.Attachments = enabled;
            prefs.Save();
        };
        RefreshVersion();
        Devices();
    }

    private readonly PointerGlyph lightPreview = new(), darkPreview = new();
    private bool settingPointer;

    private void InitializePointer()
    {
        var current = prefs.Pointer;
        var colors = new List<(string Label, uint Rgb)>
        {
            ("玫红", PointerSettings.Default.Rgb), ("橙黄", 0xffa000), ("翠绿", 0x00bc83),
            ("天蓝", 0x008bff), ("紫色", 0x8851ed)
        };
        // Keep a manually configured RGB selectable when opening settings.
        if (!colors.Any(c => c.Rgb == current.Rgb)) colors.Add(("自定", current.Rgb));
        foreach (var (label, rgb) in colors)
        {
            var content = new StackPanel();
            content.Children.Add(new Ellipse
            {
                Width = 17, Height = 17, StrokeThickness = 1, Stroke = new SolidColorBrush(Color.FromArgb(48, 0, 0, 0)),
                Fill = new SolidColorBrush(Color.FromRgb((byte)(rgb >> 16), (byte)(rgb >> 8), (byte)rgb))
            });
            content.Children.Add(new TextBlock { Text = label, Margin = new Thickness(0, 3, 0, 0), FontSize = 12 });
            var swatch = new RadioButton
            {
                Content = content, Style = (Style)FindResource("PointerChoice"), Tag = rgb,
                ToolTip = $"{label}  #{rgb:X6}"
            };
            AutomationProperties.SetName(swatch, $"辅助光标颜色，{label}");
            PointerColors.Children.Add(swatch);
        }
        PointerSize.Minimum = PointerSettings.MinimumSize;
        PointerSize.Maximum = PointerSettings.MaximumSize;
        PointerLight.Child = lightPreview;
        PointerDark.Child = darkPreview;
        foreach (var glyph in new[] { lightPreview, darkPreview })
        {
            glyph.HorizontalAlignment = HorizontalAlignment.Center;
            glyph.VerticalAlignment = VerticalAlignment.Center;
        }
        SetPointer(current);
        PointerPanel.AddHandler(RadioButton.CheckedEvent, new RoutedEventHandler((_, _) => UpdatePointer()));
        PointerSize.ValueChanged += (_, _) => UpdatePointer();
        PointerTransparency.ValueChanged += (_, _) => UpdatePointer();
    }

    private void SetPointer(PointerSettings value)
    {
        settingPointer = true;
        var mode = value.Mode switch
        {
            PointerMode.Always => PointerAlways,
            PointerMode.Off => PointerOff,
            _ => PointerAuto
        };
        mode.IsChecked = true;
        (value.Shape == PointerShape.Ring ? PointerRing : PointerArrow).IsChecked = true;
        foreach (RadioButton swatch in PointerColors.Children)
            if ((uint)swatch.Tag == value.Rgb) swatch.IsChecked = true;
        PointerSize.Value = value.Size;
        PointerTransparency.Value = value.RingTransparency;
        settingPointer = false;
        UpdatePointer();
    }

    private void UpdatePointer()
    {
        if (settingPointer) return;
        var mode = PointerAlways.IsChecked == true ? PointerMode.Always :
            PointerOff.IsChecked == true ? PointerMode.Off : PointerMode.Auto;
        var shape = PointerArrow.IsChecked == true ? PointerShape.Arrow : PointerShape.Ring;
        var swatch = PointerColors.Children.OfType<RadioButton>().First(item => item.IsChecked == true);
        var next = new PointerSettings(mode, shape, (uint)swatch.Tag, (int)PointerSize.Value,
            (int)PointerTransparency.Value);
        PointerTransparencyRow.Visibility = shape == PointerShape.Ring ? Visibility.Visible : Visibility.Collapsed;
        PointerTransparencyValue.Text = $"{next.RingTransparency}%";
        prefs.Pointer = next;
        lightPreview.Appearance = darkPreview.Appearance = next;
        ResetPointer.IsEnabled = next != PointerSettings.Default;
    }

    private void ResetPointerClick(object sender, RoutedEventArgs e) => SetPointer(PointerSettings.Default);

    private void UpdateDisplay()
    {
        prefs.Size = (int)SizeSlider.Value;
        prefs.LineSpacingPercent = (int)SpacingSlider.Value;
        SpacingValue.Text = FormattableString.Invariant($"{prefs.LineSpacingPercent / 100.0:0.00} 倍");
        LessSpacing.IsEnabled = SpacingSlider.Value > SpacingSlider.Minimum;
        MoreSpacing.IsEnabled = SpacingSlider.Value < SpacingSlider.Maximum;
        ResetSpacing.IsEnabled = prefs.LineSpacingPercent != Preferences.DefaultLineSpacing;
        InputDisplay.Apply(DisplayPreview, FontFamily, prefs);
        if (Owner is MainWindow main) main.ApplyInputDisplay();
    }

    private void LessSpacingClick(object sender, RoutedEventArgs e) => SpacingSlider.Value--;
    private void MoreSpacingClick(object sender, RoutedEventArgs e) => SpacingSlider.Value++;
    private void ResetSpacingClick(object sender, RoutedEventArgs e) => SpacingSlider.Value = Preferences.DefaultLineSpacing;

    private void RefreshVersion()
    {
        Versions.Text = $"当前版本   v{Updates.Current}        最新版本   " + (updates.Latest == null ? "待检查" : $"v{updates.Latest}");
        Notes.Text = updates.Status;
        Check.IsEnabled = !updates.Busy;
        Check.Content = updates.ActionText;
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
    private void OpenProject(object sender, RoutedEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo(ProjectUrl) { UseShellExecute = true })?.Dispose();
        }
        catch (Exception ex) when (ex is Win32Exception or InvalidOperationException)
        {
            MessageBox.Show(this, $"无法打开链接，请在浏览器中访问\n{ProjectUrl}", "关于 InputLink");
        }
    }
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
        new Window { Owner = this, Title = "第三方开源许可", Width = 660, Height = 500,
            WindowStartupLocation = WindowStartupLocation.CenterOwner,
            Content = new TextBox { IsReadOnly = true, Padding = new Thickness(18), Text = body.ToString(),
                VerticalScrollBarVisibility = ScrollBarVisibility.Auto, TextWrapping = TextWrapping.Wrap }
        }.ShowDialog();
    }
    private async void CheckClick(object sender, RoutedEventArgs e)
    {
        await updates.Check(true, canInstall: () => IsVisible && Owner is MainWindow { CanRestart: true });
        if (updates.Restarting) Application.Current.Shutdown();
    }
}
