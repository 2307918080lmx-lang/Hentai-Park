using System.Security.Cryptography;
using Microsoft.UI.Xaml;
// 密钥错误发生在主窗口创建前，需通过系统对话框反馈。
using Park.App.Interop;
using Park.App.Services;
using Park.App.Shell;
using Park.Core.Diagnostics;
// 尚未加载应用设置时，提示语言跟随系统。
using Park.Core.Localization;

namespace Park.App;

public partial class App : Application
{
    private MainWindow? _window;

    public App()
    {
        InitializeComponent();
        UnhandledException += OnUnhandledException;
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
        {
            if (e.ExceptionObject is Exception ex)
                AppLog.Instance.RecordCrashSync(ex);
        };
    }

    protected override async void OnLaunched(LaunchActivatedEventArgs args)
    {
        try
        {
            await AppHost.Instance.InitializeAsync();
        }
        catch (Exception error) when (error is CryptographicException or UnauthorizedAccessException
            or IOException or Park.Native.Bindings.StorageException.IoFailure)
        {
            // DPAPI、目录访问和核心认证均可能失败。仅展示操作建议，不暴露路径或异常详情。
            var message = L.Tr("无法打开本地数据或加密密钥。请使用原设备上的 Windows 账户，检查数据目录权限后重试。请勿删除密钥文件。");
            NativeWindowHelper.ShowStartupError(message, L.IsRtl);
            Exit();
            return;
        }
        _window = new MainWindow();
        _window.Activate();
    }

    private static void OnUnhandledException(object sender, Microsoft.UI.Xaml.UnhandledExceptionEventArgs e)
    {
        AppLog.Instance.RecordCrashSync(e.Exception);
    }
}
