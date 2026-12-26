using System.Windows;
using System.Windows.Controls;
using System.Windows.Threading;

namespace InputLink;

public partial class App : Application
{
    private Mutex? instance;

    protected override async void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        ShutdownMode = ShutdownMode.OnExplicitShutdown;
        if (UpdateInstall.IsInstaller(e.Args))
        {
            try { await Task.Run(() => UpdateInstall.RunHelper(e.Args)); Shutdown(); }
            catch (Exception) { Shutdown(1); }
            return;
        }

        EventWaitHandle? started = null;
        bool recovered = false;
        try
        {
            started = UpdateInstall.RestartSignal(e.Args, out recovered);
            if (started == null && UpdateInstall.Installing()) { Shutdown(); return; }
            instance = new Mutex(false, @"Local\InputLink.Desktop", out var single);
            if (!single)
            {
                instance.Dispose();
                instance = null;
                if (started == null) MessageBox.Show("InputLink 已运行，请切回已打开的窗口。", "InputLink");
                Shutdown();
                return;
            }

            var updates = new Updates();
            if (started != null) updates.Resumed(recovered);
            else if (!await CheckBeforeLaunch(updates)) { Shutdown(); return; }

            MainWindow = new MainWindow(updates);
            ShutdownMode = ShutdownMode.OnMainWindowClose;
            MainWindow.Show();
            await Dispatcher.InvokeAsync(() => started?.Set(), DispatcherPriority.Loaded);
        }
        catch (Exception error)
        {
            // The installer observes a failed trial process and restores the old build.
            if (started == null || recovered)
                MessageBox.Show(error switch
                {
                    UnauthorizedAccessException => "请将整个 InputLink 文件夹解压到当前用户可写的本地目录后运行。",
                    JsonException => "设置文件格式有误，请检查 preferences.json。首次迁移时也请检查旧版设置。原文件已保留。",
                    System.Security.Cryptography.CryptographicException => "无法读取设备身份或配对记录。请使用原 Windows 账户。若需重新配对，请解压到新目录，先将 preferences.json 中的 ImportLegacy 设为 false。",
                    _ => "无法启动，请检查程序目录中的配置、设备身份和写入权限。"
                }, "InputLink");
            Shutdown(1);
        }
        finally { started?.Dispose(); }
    }

    private async Task<bool> CheckBeforeLaunch(Updates updates)
    {
        using var cancel = new CancellationTokenSource();
        var status = new TextBlock { Style = (Style)FindResource("Hint") };
        var body = new StackPanel { Margin = new Thickness(22) };
        body.Children.Add(status);
        body.Children.Add(new ProgressBar { IsIndeterminate = true, Height = 4, Margin = new Thickness(0, 14, 0, 0) });
        var progress = new Window
        {
            Title = "InputLink", WindowStartupLocation = WindowStartupLocation.CenterScreen,
            Width = 354, SizeToContent = SizeToContent.Height, ResizeMode = ResizeMode.NoResize,
            Style = (Style)FindResource("BaseWindow"), Content = body
        };
        progress.Closed += (_, _) => cancel.Cancel();
        void Refresh() => status.Text = updates.Status;
        updates.Changed += Refresh;
        var check = updates.Check(true, startup: true, canInstall: () => !cancel.IsCancellationRequested,
            stop: cancel.Token);
        if (await Task.WhenAny(check, Task.Delay(350)) != check) progress.Show();
        await check;
        updates.Changed -= Refresh;
        bool open = !updates.Restarting && !cancel.IsCancellationRequested;
        if (!cancel.IsCancellationRequested) progress.Close();
        return open;
    }

    protected override void OnExit(ExitEventArgs e)
    {
        instance?.Dispose();
        base.OnExit(e);
    }
}
