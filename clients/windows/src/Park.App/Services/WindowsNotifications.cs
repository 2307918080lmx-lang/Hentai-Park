using Microsoft.Windows.AppNotifications;
using Microsoft.Windows.AppNotifications.Builder;
using Park.Core.Configuration;

namespace Park.App.Services;

/// Windows system notification bridge. Content is generic so a lock screen cannot reveal a work or source.
public sealed class WindowsNotifications : IDisposable
{
    private readonly AppNotificationManager? _manager;
    private bool _registered;

    public WindowsNotifications()
    {
        _manager = null;
        try
        {
            if (!AppNotificationManager.IsSupported()) return;
            _manager = AppNotificationManager.Default;
            var icon = Path.Combine(AppContext.BaseDirectory, "Branding", "app_icon.png");
            _manager.Register("HentaiPark", new Uri("file:///" + icon.Replace('\\', '/')));
            _registered = true;
        }
        catch { _manager = null; }
    }

    public void ShowSubscriptionUpdate()
    {
        if (!_registered || _manager is null || AppSettings.Instance.Incognito ||
            !AppSettings.Instance.AdultConfirmed || !AppSettings.Instance.SubscriptionNotifications ||
            _manager.Setting != AppNotificationSetting.Enabled) return;
        try
        {
            var text = AppSettings.Instance.SubscriptionNotificationPreview
                ? "有新的订阅更新" : "订阅检查已完成";
            var notification = new AppNotificationBuilder()
                .AddText("HentaiPark")
                .AddText(text)
                .BuildNotification();
            _manager.Show(notification);
        }
        catch { }
    }

    public void Dispose()
    {
        if (!_registered || _manager is null) return;
        try { _manager.Unregister(); } catch { }
        _registered = false;
    }
}
