// 公开读取遇到可信挑战时，将显示原站的临时 WebView2 覆盖在当前窗口内。
// 失败按钮绑定原查询和站点会话。用户确认后检查主文档并同步本站 Cookie，再恢复一次读取。
// 离开原页面、站点失效、应用锁和关闭窗口都会撤销当前交互，页面不持有插件运行时。
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.Web.WebView2.Core;
// 取当前窗口句柄，为独立浏览器控制器提供正确的父窗口。
using Park.App.Interop;
// 获取站点注册信息、会话仓库及共享 WebView2 环境。
using Park.App.Services;
// 将验证限定在触发它的窗口并响应应用锁。
using Park.App.Shell;
// 复用桌面按钮样式和工作区主题。
using Park.App.Theme;
// 应用入口未确认成年时，不能打开或提交访问确认页面。
using Park.Core.Configuration;
// 使用当前界面语言显示状态和操作。
using Park.Core.Localization;
// 只消费宿主确认过的站点读取错误。
using Park.Core.Models;
// 解析站点声明的访问门及就绪条件，不执行自动点击。
using Park.Engine.Access;
// 执行公网地址校验并保留本站 Cookie 的路径、域和有效期。
using Park.Engine.Network;

namespace Park.App.Views;

internal static class VerificationView
{
    // 仅返回布尔结果，不从页面读取作品、填写内容或 Cookie 值。
    private const string PageReadyScript = """
        rule => {
          if (document.readyState !== 'complete' || !document.body?.textContent.trim() ||
              window._cf_chl_opt || /^\s*(Just a moment|Attention Required)\b/i.test(document.title) ||
              document.querySelector('#challenge-form, #cf-challenge-running, #cf-error-details, iframe[src^="https://challenges.cloudflare.com/"]')) return false;
          return !rule || (!document.querySelector(rule.gate) && !!document.querySelector(rule.ready));
        }
        """;

    // 未获准恢复的错误继续使用调用页面原有的重试按钮。
    internal static Button? Action(Exception? failure, Func<SiteVerification, Task> retry)
    {
        if (failure is not SourceError { Verification: { } verification }) return null;
        var button = ParkKit.PrimaryButton(L.Tr("去验证"));
        button.Click += async (_, _) =>
        {
            if (!button.IsEnabled || !button.IsLoaded || MainWindow.OwnerOf(button) is not {} window ||
                window.HasVerification || window.IsGated) return;
            var current = AppHost.Instance.Sources.GetSource(verification.Source);
            if (current == null || !verification.CanOpen(current.Key, current.ScriptSha256, current.Enabled, AppSettings.Instance.AdultConfirmed))
            {
                button.Content = L.Tr("无法打开原站，请稍后重试");
                return;
            }
            button.IsEnabled = false;
            using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(verification.Session);
            void Leave(object sender, RoutedEventArgs e) => lifetime.Cancel();
            button.Unloaded += Leave;
            try
            {
                if (await OpenAsync(window, verification, lifetime) && !lifetime.IsCancellationRequested &&
                    button.IsLoaded && !window.IsGated)
                    await retry(verification);
            }
            catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
            finally
            {
                button.Unloaded -= Leave;
                button.IsEnabled = true;
            }
        };
        return button;
    }

    // 验证页与原按钮共用取消范围。只有页面检查与分区写入都完成才返回 true。
    private static async Task<bool> OpenAsync(MainWindow window, SiteVerification verification, CancellationTokenSource lifetime)
    {
        var app = AppHost.Instance;
        var source = app.Sources.GetSource(verification.Source);
        if (window.Content is not Grid root || source is not { Enabled: true }) return false;
        var token = lifetime.Token;
        var page = verification.Page;
        var panel = new Grid { Background = ParkTheme.Current.Workspace, Padding = new Thickness(16), RowSpacing = 8 };
        panel.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        panel.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        panel.RowDefinitions.Add(new RowDefinition());
        var heading = new TextBlock { Text = source.Manifest.Name + " · " + page.IdnHost, TextWrapping = TextWrapping.Wrap };
        var notice = new TextBlock { Text = L.Tr("正在加载"), TextWrapping = TextWrapping.Wrap };
        var finish = ParkKit.PrimaryButton(L.Tr("完成并重试"));
        finish.IsEnabled = false;
        var cancel = ParkKit.TonalButton(L.Tr("取消"));
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        buttons.Children.Add(finish);
        buttons.Children.Add(cancel);
        var bar = new Grid { ColumnSpacing = 12 };
        bar.ColumnDefinitions.Add(new ColumnDefinition());
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        Grid.SetColumn(buttons, 1);
        bar.Children.Add(heading);
        bar.Children.Add(buttons);
        panel.Children.Add(bar);
        Grid.SetRow(notice, 1);
        panel.Children.Add(notice);
        var viewport = new Grid();
        Grid.SetRow(viewport, 2);
        panel.Children.Add(viewport);
        Grid.SetRow(panel, 1);
        root.Children.Add(panel);
        cancel.Focus(FocusState.Programmatic);

        CoreWebView2Controller? controller = null;
        var completed = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        void Stop()
        {
            // 原生窗口和 XAML 分别隐藏，避免锁屏时仍在等待异步清理的面板遮挡解锁页。
            panel.Visibility = Visibility.Collapsed;
            if (controller != null) controller.IsVisible = false;
            lifetime.Cancel();
        }
        void CheckSource()
        {
            if (!window.DispatcherQueue.HasThreadAccess)
            {
                window.DispatcherQueue.TryEnqueue(CheckSource);
                return;
            }
            if (completed.Task.IsCompleted) return;
            if (window.IsGated || app.Sources.GetSource(source.Key) != source ||
                !verification.CanOpen(source.Key, source.ScriptSha256, source.Enabled, AppSettings.Instance.AdultConfirmed)) Stop();
        }
        void Layout(object? sender, object e)
        {
            if (controller == null || viewport.XamlRoot == null || token.IsCancellationRequested) return;
            var rect = viewport.TransformToVisual(root).TransformBounds(
                new Windows.Foundation.Rect(0, 0, viewport.ActualWidth, viewport.ActualHeight));
            var scale = viewport.XamlRoot.RasterizationScale;
            controller.Bounds = new System.Drawing.Rectangle((int)(rect.X * scale), (int)(rect.Y * scale),
                (int)(rect.Width * scale), (int)(rect.Height * scale));
            controller.IsVisible = rect.Width > 0 && rect.Height > 0 && !window.IsGated;
        }
        cancel.Click += (_, _) => Stop();
        window.StopVerification += Stop;
        app.Sources.SourcesChanged += CheckSource;
        viewport.LayoutUpdated += Layout;
        using var registration = token.Register(() => completed.TrySetCanceled(token));
        try
        {
            var manifest = await app.Sources.ReadPluginManifestAsync(source, token);
            CheckSource();
            token.ThrowIfCancellationRequested();
            if (!verification.Allows(page.AbsoluteUri, false) || !PublicAddressValidator.HostInDomains(page.IdnHost, manifest.Domains))
                throw new InvalidOperationException();
            var gate = AccessChallengeEngine.ParseConfirmation(manifest.RawManifest["network"] as JsonObject);
            if (verification.DeclaredGate && gate == null) throw new InvalidOperationException();
            // 主页面已限定为站点同源域名。与目录请求一致，允许系统代理返回专用 Fake IP 段。
            await PublicAddressValidator.ResolveValidatedAddressesAsync(page.IdnHost, allowFakeIp: true, token);
            var env = await app.JsEngine.EnsureEnvironmentAsync();
            token.ThrowIfCancellationRequested();
            var options = env.CreateCoreWebView2ControllerOptions();
            options.ProfileName = "verify_" + Guid.NewGuid().ToString("N");
            options.IsInPrivateModeEnabled = true;
            controller = await env.CreateCoreWebView2ControllerAsync(NativeWindowHelper.GetHwnd(window), options);
            controller.IsVisible = false;
            token.ThrowIfCancellationRequested();
            var web = controller.CoreWebView2;
            if (!web.Profile.IsInPrivateModeEnabled || web.Profile.ProfileName != options.ProfileName)
                throw new InvalidOperationException();

            web.Settings.IsWebMessageEnabled = false;
            web.Settings.AreHostObjectsAllowed = false;
            web.Settings.AreDevToolsEnabled = false;
            web.Settings.AreDefaultContextMenusEnabled = false;
            web.Settings.IsGeneralAutofillEnabled = false;
            web.Settings.IsPasswordAutosaveEnabled = false;
            if (verification.UserAgent is { Length: > 0 } ua) web.Settings.UserAgent = ua;
            web.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
            web.NewWindowRequested += (_, e) => e.Handled = true;
            web.DownloadStarting += (_, e) => e.Cancel = true;
            web.ServerCertificateErrorDetected += (_, e) => e.Action = CoreWebView2ServerCertificateErrorAction.Cancel;
            web.FrameNavigationStarting += (_, e) => e.Cancel = e.Uri != "about:blank" && !verification.Allows(e.Uri, true);
            web.AddWebResourceRequestedFilter("*", CoreWebView2WebResourceContext.All);
            // 验证服务只能作为子资源出现，不能成为顶层页面或获得原站请求头。
            Task<System.Net.IPAddress[]>? challengeHost = null;
            web.WebResourceRequested += async (_, e) =>
            {
                var address = e.Request.Uri;
                if (verification.Allows(address, false)) return;
                using var deferred = e.GetDeferral();
                if (verification.Allows(address, true))
                {
                    try
                    {
                        challengeHost ??= PublicAddressValidator.ResolveValidatedAddressesAsync(new Uri(address).IdnHost, allowFakeIp: true, token);
                        await challengeHost;
                        if (!token.IsCancellationRequested) return;
                    }
                    catch (Exception) { if (!token.IsCancellationRequested) notice.Text = L.Tr("无法打开原站"); }
                }
                if (!token.IsCancellationRequested) e.Response = env.CreateWebResourceResponse(Stream.Null, 403, "Forbidden", "");
            };

            var initial = app.Cookies.VerificationCookies(source.Key, page, manifest.Domains);
            var manager = web.CookieManager;
            foreach (var item in initial)
            {
                var cookie = manager.CreateCookie(item.Name, item.Value, item.HostOnly ? item.Domain : "." + item.Domain, item.Path);
                cookie.IsHttpOnly = item.HttpOnly;
                cookie.IsSecure = item.Secure;
                if (item.ExpiresAtMs is long expiry) cookie.Expires = DateTimeOffset.FromUnixTimeMilliseconds(expiry).UtcDateTime;
                manager.AddOrUpdateCookie(cookie);
            }
            // 只有当前主文档可以放行。部分挑战会返回 200，必须同时检查响应头与页面。
            ulong navigation = 0;
            Uri? document = null;
            bool challenged = false;
            bool ready = false, saving = false;
            web.NavigationStarting += (_, e) =>
            {
                e.Cancel = saving || !verification.Allows(e.Uri, false);
                if (e.Cancel) return;
                navigation = e.NavigationId;
                document = new Uri(e.Uri);
                challenged = false;
                ready = finish.IsEnabled = false;
                notice.Text = L.Tr("正在加载");
            };
            web.WebResourceResponseReceived += (_, e) =>
            {
                if (token.IsCancellationRequested || !Uri.TryCreate(e.Request.Uri, UriKind.Absolute, out var url) ||
                    url != document || !e.Response.Headers.Contains("cf-mitigated") ||
                    !string.Equals(e.Response.Headers.GetHeader("cf-mitigated"), "challenge", StringComparison.OrdinalIgnoreCase)) return;
                challenged = true;
                ready = finish.IsEnabled = false;
                notice.Text = L.Tr("站点验证暂未完成");
            };
            web.NavigationCompleted += (_, e) =>
            {
                if (e.NavigationId != navigation || token.IsCancellationRequested) return;
                ready = !challenged && e.IsSuccess && e.HttpStatusCode is >= 200 and < 300 && verification.Allows(web.Source, false);
                finish.IsEnabled = ready && !saving;
                notice.Text = ready ? L.Tr("请在原站完成验证后再重试") : L.Tr("站点验证暂未完成");
            };
            finish.Click += async (_, _) =>
            {
                if (!ready || saving || token.IsCancellationRequested || window.IsGated) return;
                var current = navigation;
                saving = true;
                finish.IsEnabled = false;
                try
                {
                    var rule = gate == null ? "null" : JsonSerializer.Serialize(new { gate = gate.Selector, ready = gate.ReadySelector });
                    var passed = await web.ExecuteScriptAsync($"({PageReadyScript})({rule})").WaitAsync(token);
                    if (passed != "true")
                    {
                        notice.Text = L.Tr("站点验证暂未完成");
                        return;
                    }
                    if (gate is { RequiredCookies.Count: > 0 })
                    {
                        // 必要 Cookie 必须实际适用于当前文档，其他路径和子框架均不能代替。
                        var active = await manager.GetCookiesAsync(web.Source).WaitAsync(token);
                        if (gate.RequiredCookies.Any(name => !active.Any(c => c.Name == name && c.Value.Length > 0 &&
                            PublicAddressValidator.HostInDomains(c.Domain.TrimStart('.'), manifest.Domains))))
                        {
                            notice.Text = L.Tr("站点验证暂未完成");
                            return;
                        }
                    }
                    var cookies = await manager.GetCookiesAsync(string.Empty).WaitAsync(token);
                    var after = cookies.Select(c => new StoredCookie(c.Name, c.Value, c.Domain.TrimStart('.').ToLowerInvariant(),
                        c.Path, c.IsSecure, c.IsHttpOnly, c.IsSession ? null : new DateTimeOffset(c.Expires.ToUniversalTime()).ToUnixTimeMilliseconds(),
                        !c.Domain.StartsWith('.'))).ToList();
                    CheckSource();
                    token.ThrowIfCancellationRequested();
                    if (current != navigation || window.IsGated || !ready || !verification.Allows(web.Source, false)) return;
                    await app.Cookies.CompleteVerificationAsync(source.Key, page, manifest.Domains, initial, after, token);
                    completed.TrySetResult(true);
                }
                catch (OperationCanceledException) when (token.IsCancellationRequested) { }
                catch (Exception) { notice.Text = L.Tr("保存失败，请重试"); }
                finally
                {
                    saving = false;
                    finish.IsEnabled = ready && !completed.Task.IsCompleted;
                }
            };
            Layout(null, EventArgs.Empty);
            web.Navigate(page.AbsoluteUri);
            return await completed.Task;
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { return false; }
        catch (Exception)
        {
            if (token.IsCancellationRequested) return false;
            notice.Text = L.Tr("无法打开原站");
            finish.IsEnabled = false;
            return await completed.Task;
        }
        finally
        {
            window.StopVerification -= Stop;
            app.Sources.SourcesChanged -= CheckSource;
            viewport.LayoutUpdated -= Layout;
            controller?.Close();
            root.Children.Remove(panel);
        }
    }
}
