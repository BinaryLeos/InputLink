using System.Windows;

namespace InputLink;

public partial class App : Application
{
    private Mutex? instance;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        instance = new Mutex(true, @"Local\InputLink.Desktop", out var single);
        if (!single) { MessageBox.Show("InputLink 已运行，请切回已打开的窗口。", "InputLink"); Shutdown(); return; }
        try { new MainWindow().Show(); }
        catch (Exception)
        {
            MessageBox.Show("无法启动，请检查当前 Windows 账户是否能访问本地设备身份和设置。", "InputLink");
            Shutdown(1);
        }
    }

    protected override void OnExit(ExitEventArgs e)
    {
        instance?.Dispose();
        base.OnExit(e);
    }
}
