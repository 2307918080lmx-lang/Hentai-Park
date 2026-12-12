using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.Core.Localization;
using Park.Engine.Sources;

namespace Park.App.Views;

internal static class SiteAccountDialog
{
    internal static void Attach(MenuFlyout menu, FrameworkElement anchor, InstalledSourceRecord source)
    {
        var item = new MenuFlyoutItem { Text = L.Tr("站点账号") };
        bool loading = false;
        menu.Opening += async (_, _) =>
        {
            if (loading || !source.Enabled) return;
            loading = true;
            try
            {
                var manifest = await AppHost.Instance.Sources.ReadPluginManifestAsync(source, CancellationToken.None);
                var supported = manifest.RawManifest["account"] is JsonObject &&
                    manifest.RawManifest["capabilities"]?["status"]?.GetValue<bool>() == true;
                if (supported && !menu.Items.Contains(item)) menu.Items.Add(item);
                if (!supported) menu.Items.Remove(item);
            }
            catch { menu.Items.Remove(item); }
            finally { loading = false; }
        };
        item.Click += async (_, _) =>
        {
            if (anchor.XamlRoot is { } root) await ShowAsync(root, source);
        };
    }

    private static async Task ShowAsync(XamlRoot root, InstalledSourceRecord source)
    {
        var manager = AppHost.Instance.Sources;
        var fingerprint = source.ScriptSha256;
        var panel = new StackPanel { Spacing = 12 };
        var message = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var dialog = new ContentDialog { XamlRoot = root, Title = source.Manifest.Name + " · " + L.Tr("站点账号"),
            CloseButtonText = L.Tr("关闭"), Content = new ScrollViewer { Content = panel } };
        using var lifetime = new CancellationTokenSource();
        dialog.Closed += (_, _) => lifetime.Cancel();
        bool busy = false;
        async Task ShowStatus(JsonObject? verified = null)
        {
            panel.Children.Clear();
            var manifest = await manager.ReadPluginManifestAsync(source, lifetime.Token);
            if (manifest.RawManifest["account"] is not JsonObject form) throw new InvalidDataException();
            var status = verified ?? await manager.AccountStatusAsync(source, fingerprint, lifetime.Token);
            lifetime.Token.ThrowIfCancellationRequested();
            string Caption(JsonNode? key) => L.TranslatePlugin(manifest.I18n, key?.ToString() ?? "");
            if (status["loggedIn"]!.GetValue<bool>())
            {
                panel.Children.Add(new TextBlock { Text = status["name"]?.ToString() is { Length: > 0 } name ? name : L.Tr("已登录") });
                var logout = new Button { Content = L.Tr("退出登录") };
                var confirm = new MenuFlyout();
                var action = new MenuFlyoutItem { Text = L.Tr("确定") };
                action.Click += async (_, _) => { confirm.Hide(); await Run(() => Update(null)); };
                confirm.Items.Add(action);
                var cancel = new MenuFlyoutItem { Text = L.Tr("取消") };
                cancel.Click += (_, _) => confirm.Hide();
                confirm.Items.Add(cancel);
                logout.Flyout = confirm;
                panel.Children.Add(logout);
            }
            else if (form["fields"] is JsonArray fields && fields.Count > 0)
            {
                panel.Children.Add(new TextBlock { Text = L.Tr("登录信息会发送给原站，登录会话会保存在本机。"), TextWrapping = TextWrapping.Wrap });
                if (form["hint"]?.ToString() is { Length: > 0 } hint)
                    panel.Children.Add(new TextBlock { Text = Caption(hint), TextWrapping = TextWrapping.Wrap });
                var inputs = new Dictionary<string, Func<string>>();
                var required = new Dictionary<string,string>();
                foreach (var field in fields.OfType<JsonObject>())
                {
                    if (field["key"]?.ToString() is not { Length: > 0 } key) continue;
                    var label = Caption(field["label"] ?? field["key"]);
                    if (field["optional"]?.GetValue<bool>() != true) required[key] = label;
                    if (field["secret"]?.GetValue<bool>() == true || form["type"]?.ToString() is "session" or "cookies")
                    {
                        var secret = new PasswordBox { Header = label };
                        panel.Children.Add(secret); inputs[key] = () => secret.Password;
                    }
                    else
                    {
                        var text = new TextBox { Header = label };
                        panel.Children.Add(text); inputs[key] = () => text.Text;
                    }
                }
                var login = new Button { Content = L.Tr("登录") };
                login.Click += async (_, _) => await Run(async () =>
                {
                    var missing = required.Where(field => inputs[field.Key]().Length == 0).Select(field => field.Value).ToArray();
                    if (missing.Length > 0)
                    {
                        message.Text = L.Tr("请填写：{fields}", new Dictionary<string,object?> { ["fields"] = string.Join(", ", missing) });
                        return;
                    }
                    var values = new JsonObject();
                    foreach (var (key, read) in inputs) values[key] = read();
                    await Update(values);
                });
                panel.Children.Add(login);
            }
            else panel.Children.Add(new TextBlock { Text = L.Tr("已退出登录") });
            panel.Children.Add(message);
        }
        async Task Update(JsonObject? values)
        {
            var status = await manager.ChangeAccountAsync(source, fingerprint, values, lifetime.Token);
            if (status["loggedIn"]!.GetValue<bool>() != (values != null)) throw new InvalidDataException();
            await ShowStatus(status);
        }
        async Task Run(Func<Task> operation)
        {
            if (busy) return;
            busy = true;
            panel.IsHitTestVisible = false;
            message.Text = "";
            try { await operation(); }
            catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
            catch
            {
                message.Text = L.Tr("操作失败，请重试");
                if (!panel.Children.Contains(message))
                {
                    panel.Children.Add(message);
                    var retry = new Button { Content = L.Tr("重试") };
                    retry.Click += async (_, _) => await Run(() => ShowStatus());
                    panel.Children.Add(retry);
                }
            }
            finally { busy = false; panel.IsHitTestVisible = true; }
        }
        dialog.Opened += async (_, _) => await Run(() => ShowStatus());
        await dialog.ShowAsync();
    }
}
