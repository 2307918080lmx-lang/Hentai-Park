using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
// 接收原站验证通过后允许重读的同一条目录请求。
using Park.Core.Models;

namespace Park.App.Views;

internal static class DiscoveryFeed
{
    internal static FrameworkElement Create(string source, WorkNavigationCallbacks actions, DiscoveryTitles titles, List<Action> reload)
    {
        var shelf = new StackPanel { MinHeight = 36, Spacing = 8 };
        CancellationTokenSource? pending = null;
        bool visible = false, loaded = false;
        async Task Load(SiteVerification? resume = null)
        {
            if (!shelf.IsLoaded || !visible || AppSettings.Instance.DataSavingMode || !AppSettings.Instance.ShowsHomeWorks(source)) return;
            pending?.Cancel();
            using var request = new CancellationTokenSource();
            pending = request;
            loaded = true;
            try
            {
                var page = await AppHost.Instance.Sources.FetchFeedAsync(source, ct: request.Token, resume: resume);
                if (request.IsCancellationRequested) return;
                var cards = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                foreach (var work in page.Items.Where(w => !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)).Take(12))
                    cards.Children.Add(WorkCardBuilder.CreateCard(work, actions, width: 152, bindTitle: titles.Bind));
                shelf.Children.Clear();
                if (cards.Children.Count > 0) shelf.Children.Add(new ScrollViewer { Content = cards, HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
                    HorizontalScrollMode = ScrollMode.Enabled, VerticalScrollMode = ScrollMode.Disabled, VerticalScrollBarVisibility = ScrollBarVisibility.Disabled });
                else shelf.Children.Add(new TextBlock { Text = L.Tr("没有结果") });
            }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (Exception error)
            {
                var verify = VerificationView.Action(error, Load);
                var existing = shelf.Children.FirstOrDefault() as ScrollViewer;
                shelf.Children.Clear();
                if (existing != null) shelf.Children.Add(existing);
                shelf.Children.Add(new TextBlock { Text = verify == null ? L.Tr("加载失败") : L.Tr("站点验证暂未完成") });
                shelf.Children.Add(verify ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = Load()));
            }
            finally { if (pending == request) pending = null; }
        }
        void Refresh() { if (visible) _ = Load(); else loaded = false; }
        shelf.EffectiveViewportChanged += (sender, e) =>
        {
            var rect = e.EffectiveViewport;
            visible = rect.Bottom > 0 && rect.Right > 0 && rect.Top < shelf.ActualHeight && rect.Left < shelf.ActualWidth;
            if (visible && !loaded) _ = Load();
        };
        shelf.Loaded += (_, _) => { reload.Add(Refresh); if (visible && !loaded) _ = Load(); };
        shelf.Unloaded += (_, _) => { reload.Remove(Refresh); pending?.Cancel(); loaded = false; };
        return shelf;
    }
}
