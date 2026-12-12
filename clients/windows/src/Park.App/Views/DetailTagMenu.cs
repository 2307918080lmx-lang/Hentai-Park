using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Services;
using Park.Core;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Native.Bindings;
using Windows.ApplicationModel.DataTransfer;

namespace Park.App.Views;

internal static class DetailTagMenu
{
    public static async Task<Dictionary<(string, string), string>> ReadLabelsAsync(WorkDetail work)
    {
        var result = new Dictionary<(string, string), string>();
        var source = work.Item.Source;
        var locale = L.CurrentLocale;
        try
        {
            var bytes = await AppHost.Instance.Database.DictionaryAsync(source, locale, CancellationToken.None);
            if (bytes == null) return result;
            using var pack = new SearchDictionary(bytes, source, locale);
            foreach (var group in work.TagGroups)
                foreach (var tag in group.Tags)
                    if (pack.Translation(tag.Name,group.Namespace) is { } text) result[(group.Namespace,tag.Name)] = text;
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or PreferenceException) { }
        return result;
    }

    public static void Attach(Button button, TextBlock status, string source, TagEntry tag, string scope,
        string? dictionary, bool subscriptions)
    {
        var menu = new MenuFlyout();
        CancellationTokenSource? current = null;
        void Message(string text)
        {
            status.Text = text;
            status.Visibility = Visibility.Visible;
        }
        void Action(string label, Func<CancellationToken, Task> run)
        {
            var item = new MenuFlyoutItem { Text = label };
            item.Click += async (_,_) =>
            {
                if (current != null) return;
                using var request = new CancellationTokenSource();
                current = request;
                try { await run(request.Token); }
                catch (OperationCanceledException) when (request.IsCancellationRequested) { }
                catch (Exception) { if (!request.IsCancellationRequested) Message(L.Tr("操作失败，请重试")); }
                finally { current = null; }
            };
            menu.Items.Add(item);
        }
        button.Unloaded += (_,_) => current?.Cancel();
        button.ContextFlyout = menu;
        Action(L.Tr("复制"), _ =>
        {
            Copy(tag.Name);
            Message(Label("已复制「{label}」",tag.Name));
            return Task.CompletedTask;
        });
        Action(L.Tr("翻译"), ct => TranslateAsync(button, tag.Name, dictionary, ct));
        if (subscriptions) Action(L.Tr("订阅此标签更新"), async ct =>
        {
            var input = JsonSerializer.Serialize(new {keyword=tag.Keyword,filters=tag.Filters ?? new JsonObject()});
            var app = AppHost.Instance;
            var (id,added) = await Park.Library.DetailSubscriptions.SaveAsync(app.Database,source,"filter",input,tag.Name,app.Sources.NormalizeSubscriptionAsync,ct);
            ct.ThrowIfCancellationRequested();
            Message(added?L.Tr("已添加更新订阅"):L.Tr("该订阅目标已存在"));
            if(!added)return;
            if (!AppSettings.Instance.Incognito && !await app.Subscriptions.CheckAsync(id, source, true, ct))
                Message(L.Tr("已添加更新订阅") + " · " + L.Tr("检查失败：{code}",new Dictionary<string,object?> {["code"]="CHECK"}));
        });
        void Block(string key, string rule) => Action(Label(key,rule), async _ =>
        {
            await AppSettings.Instance.AddBlockedTagAsync(rule);
            Message(Label("已屏蔽「{label}」，列表中将隐藏带有该标签的作品",rule));
        });
        Block("屏蔽「{label}」",tag.Name);
        if (scope.Length > 0) Block("仅屏蔽「{label}」",scope + ":" + tag.Name);
    }

    private static string Label(string template,string value) =>
        L.Tr(template,new Dictionary<string,object?> {["label"]=value});

    private static void Copy(string text)
    {
        var package = new DataPackage();
        package.SetText(text);
        Clipboard.SetContent(package);
    }

    private static async Task TranslateAsync(FrameworkElement owner, string original, string? dictionary, CancellationToken ct)
    {
        var body = new StackPanel { Spacing=8 };
        body.Children.Add(new TextBlock { Text=original, IsTextSelectionEnabled=true, TextWrapping=TextWrapping.Wrap });
        var result = new TextBlock { IsTextSelectionEnabled=true, TextWrapping=TextWrapping.Wrap };
        if (dictionary != null) body.Children.Add(new TextBlock { Text=L.Tr("词库译文") });
        body.Children.Add(result);
        var retry = new Button { Content=L.Tr("重试"), Visibility=Visibility.Collapsed };
        body.Children.Add(retry);
        var dialog = new ContentDialog { XamlRoot=owner.XamlRoot, Title=L.Tr("划词翻译"), Content=body,
            PrimaryButtonText=L.Tr("复制译文"), CloseButtonText=L.Tr("关闭"), IsPrimaryButtonEnabled=false };
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(ct);
        async Task Load()
        {
            retry.Visibility=Visibility.Collapsed;
            result.Text=L.Tr("正在翻译");
            try
            {
                var text=dictionary ?? await ContentTranslation.TranslateAsync(original, lifetime.Token);
                lifetime.Token.ThrowIfCancellationRequested();
                result.Text=text;
                dialog.IsPrimaryButtonEnabled=true;
            }
            catch (Exception) { if (!lifetime.IsCancellationRequested) {result.Text=L.Tr("翻译失败，请重试");retry.Visibility=Visibility.Visible;} }
        }
        retry.Click += async (_,_) => await Load();
        bool open = false;
        dialog.Opened += async (_,_) =>
        {
            open = true;
            if (ct.IsCancellationRequested) dialog.Hide();
            else await Load();
        };
        dialog.Closed += (_,_) => open = false;
        dialog.PrimaryButtonClick += (_,args) => {args.Cancel=true;Copy(result.Text);};
        void Dismiss(object sender, RoutedEventArgs args) { if (open) dialog.Hide(); }
        owner.Unloaded += Dismiss;
        try { await dialog.ShowAsync(); }
        finally { owner.Unloaded -= Dismiss; lifetime.Cancel(); }
    }
}
