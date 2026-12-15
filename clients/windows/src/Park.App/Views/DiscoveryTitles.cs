using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;

namespace Park.App.Views;

internal sealed class DiscoveryTitles
{
    private readonly Dictionary<Button, Action> _updates = new();
    private readonly Dictionary<(string Language, string Text), string> _cache = new();
    private readonly SemaphoreSlim _slots = new(3);
    private readonly TextBlock _status = new() { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
    private bool? _manual;
    private int _attempt;
    private bool Enabled => _manual ?? AppSettings.Instance.AutoTranslateContent;
    internal FrameworkElement Controls { get; }

    internal DiscoveryTitles()
    {
        var c = ParkTheme.Current;
        var button = new DropDownButton
        {
            Content = L.Tr("内容翻译"),
            Background = c.ContainerHighest,
            Foreground = c.OnSurface,
            BorderThickness = new Thickness(0),
            CornerRadius = new CornerRadius(6),
            Padding = new Thickness(12, 6, 10, 6),
            MinHeight = 34,
        };
        button.Resources["ButtonBackgroundPointerOver"] = c.ContainerHighestPointerOver;
        button.Resources["ButtonBackgroundPressed"] = c.ContainerHighestPressed;
        button.Resources["ButtonForegroundPointerOver"] = c.OnSurface;
        button.Resources["ButtonForegroundPressed"] = c.OnSurface;
        var menu = new MenuFlyout();
        var translate = new MenuFlyoutItem { Text = L.Tr("翻译当前页面") };
        var original = new MenuFlyoutItem { Text = L.Tr("显示原文（仅当前页面）") };
        translate.Click += (_, _) => { _manual = true; Refresh(); };
        original.Click += (_, _) => { _manual = false; Refresh(); };
        menu.Opening += (_, _) => original.IsEnabled = Enabled;
        menu.Items.Add(translate);
        menu.Items.Add(original);
        button.Flyout = menu;
        ToolTipService.SetToolTip(button, L.Tr("翻译时，所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词会发送给 Google 翻译。已命中当前语言词包的内容不发送；账号凭据、Cookie 和阅读记录不作为翻译数据发送。"));
        Controls = new StackPanel { Spacing = 4, Children = { button, _status } };
        Controls.Loaded += (_, _) => AppSettings.Instance.Changed += Changed;
        Controls.Unloaded += (_, _) => AppSettings.Instance.Changed -= Changed;
    }

    private void Changed(SettingsDomain domain, string key)
    {
        if (key == "autoTranslateContent") Controls.DispatcherQueue.TryEnqueue(() => { _manual = null; Refresh(); });
    }

    private void Refresh()
    {
        _attempt++;
        _status.Visibility = Visibility.Collapsed;
        foreach (var update in _updates.Values.ToArray()) update();
    }

    internal void Bind(Button button, TextBlock title)
    {
        var source = title.Text;
        var visible = false;
        var tried = -1;
        CancellationTokenSource? pending = null;
        void Display(string text)
        {
            title.Text = text;
            AutomationProperties.SetName(button, text);
            ToolTipService.SetToolTip(button, text);
        }
        async Task Update()
        {
            if (!visible || !title.IsLoaded || !Enabled)
            {
                pending?.Cancel();
                tried = -1;
                if (!Enabled) Display(source);
                return;
            }
            var key = (L.CurrentLocale, source);
            if (_cache.TryGetValue(key, out var cached)) { Display(cached); return; }
            if (tried == _attempt || string.IsNullOrWhiteSpace(source)) return;
            tried = _attempt;
            pending?.Cancel();
            using var request = new CancellationTokenSource();
            pending = request;
            try
            {
                await _slots.WaitAsync(request.Token);
                try
                {
                    var translated = await ContentTranslation.TranslateAsync(source, request.Token);
                    request.Token.ThrowIfCancellationRequested();
                    _cache[key] = translated;
                    Display(translated);
                }
                finally { _slots.Release(); }
            }
            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
            catch (Exception)
            {
                if (!request.IsCancellationRequested)
                {
                    _status.Text = L.Tr("翻译失败，请重试");
                    _status.Visibility = Visibility.Visible;
                }
            }
            finally { if (ReferenceEquals(request, pending)) pending = null; }
        }
        title.EffectiveViewportChanged += (sender, args) =>
        {
            var rect = args.EffectiveViewport;
            visible = rect.Width > 0 && rect.Height > 0 && rect.Right > 0 && rect.Bottom > 0 &&
                      rect.Left < title.ActualWidth && rect.Top < title.ActualHeight;
            _ = Update();
        };
        title.Loaded += (_, _) => { _updates[button] = () => _ = Update(); _ = Update(); };
        title.Unloaded += (_, _) => { _updates.Remove(button); visible = false; tried = -1; pending?.Cancel(); };
    }
}
