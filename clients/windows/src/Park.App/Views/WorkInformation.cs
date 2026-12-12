using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Views;

internal static class WorkInformation
{
    public static Grid Create(WorkItem work, SourceManifest source, MainWindow window)
    {
        var host = new Grid { Padding = new Thickness(24, 18, 24, 32) };
        CancellationTokenSource? loading = null;
        var loaded = false;

        async Task ReadAsync(SiteVerification? resume = null)
        {
            if (loading != null || loaded || !host.IsLoaded) return;
            using var request = new CancellationTokenSource();
            loading = request;
            host.Children.Clear();
            host.Children.Add(new ProgressRing { IsActive = true, Width = 38, Height = 38 });
            try
            {
                var data = await AppHost.Instance.Sources.FetchMetadataAsync(work.Source, work.Id,
                    request.Token, (page, replay, token) => SiteReview.ShowAsync(host, window, page, replay, token), resume);
                request.Token.ThrowIfCancellationRequested();
                var content = new StackPanel { Spacing = 12, MaxWidth = 900, HorizontalAlignment = HorizontalAlignment.Left };
                content.Children.Add(ParkKit.SerifHeader(data["title"]!.ToString(), 26));
                void AddText(string value)
                {
                    if (!string.IsNullOrWhiteSpace(value))
                        content.Children.Add(new TextBlock { Text = value, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true });
                }
                AddText(data["code"]?.ToString() ?? "");
                if (data["cover"]?.ToString() is { Length: > 0 } cover)
                {
                    var image = new Image { MaxHeight = 300, Stretch = Stretch.Uniform, HorizontalAlignment = HorizontalAlignment.Left };
                    content.Children.Add(image);
                    _ = WorkCardBuilder.LoadCoverIntoImageAsync(source, cover, image);
                }
                AddText(data["description"]?.ToString() ?? "");
                foreach (var (key, label) in new[] {
                    ("releaseDate", "发行日期"), ("duration", "时长"), ("director", "导演"), ("studio", "制作商"),
                    ("publisher", "发行商"), ("series", "系列"), ("rating", "评分"), ("actors", "演员"), ("authors", "作者"), ("tags", "标签") })
                {
                    var value = data[key] is JsonArray array
                        ? string.Join(", ", array.Select(item => item?.ToString()).Where(item => !string.IsNullOrWhiteSpace(item)))
                        : data[key]?.ToString();
                    if (!string.IsNullOrWhiteSpace(value)) AddText(L.Tr(label) + "  " + value);
                }
                host.Children.Clear();
                host.Children.Add(new ScrollViewer { Content = content });
                loaded = true;
            }
            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (Exception error)
            {
                host.Children.Clear();
                var verify = VerificationView.Action(error, ReadAsync);
                var retry = verify ?? ParkKit.PrimaryButton(L.Tr("重试"), "\uE72C", () => _ = ReadAsync());
                var message = verify == null ? L.Tr("站点加载失败，请重试") : L.Tr("站点验证暂未完成");
                host.Children.Add(ParkKit.EmptyState("\uE783", message, source.Name, retry));
            }
            finally
            {
                if (ReferenceEquals(loading, request)) loading = null;
            }
        }
        host.Loaded += (_, _) => _ = ReadAsync();
        host.Unloaded += (_, _) => { loading?.Cancel(); loading = null; };
        return host;
    }
}
