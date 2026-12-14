using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Theme;
using Park.App.Services;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Engine.Sources;

namespace Park.App.Views;

public static partial class LibraryAndSettingsViews
{
    private static FrameworkElement RepositoryActions(TextBlock status, Action refresh)
    {
        var manager = AppHost.Instance.Sources;
        var tools = new StackPanel { Orientation=Orientation.Horizontal, Spacing = 8 };
        var lifetime = new CancellationTokenSource();
        var updates = new TextBlock { VerticalAlignment = VerticalAlignment.Center };
        var timer = new DispatcherTimer { Interval = TimeSpan.FromHours(6) };
        var scanning = false;
        async Task CountUpdates()
        {
            if (scanning || lifetime.IsCancellationRequested) return;
            scanning = true;
            var token = lifetime.Token;
            var count = 0;
            try
            {
                foreach (var url in manager.RepositoryUrls)
                {
                    if (token.IsCancellationRequested) return;
                    using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
                    timeout.CancelAfter(TimeSpan.FromSeconds(20));
                    try
                    {
                        var rows = await manager.CheckRepositoryAsync(url, timeout.Token);
                        count += rows.Count(row => manager.IsRegistered(row.Key));
                    }
                    catch (Exception) { continue; }
                }
                if (!token.IsCancellationRequested)
                    updates.Text = count > 0 ? L.Tr("更新全部") + $" ({count})" : "";
            }
            finally { scanning = false; }
        }
        timer.Tick += async (_, _) => await CountUpdates();
        tools.Loaded += async (_, _) =>
        {
            if (lifetime.IsCancellationRequested) lifetime = new CancellationTokenSource();
            timer.Start();
            await CountUpdates();
        };
        tools.Unloaded += (_, _) => { timer.Stop(); lifetime.Cancel(); };
        var buttons = new List<Button>();
        void AddAction(string label, Func<Task> run)
        {
            var button = ParkKit.TonalButton(L.Tr(label));
            buttons.Add(button);
            tools.Children.Add(button);
            button.Click += async (_, _) =>
            {
                foreach (var b in buttons) b.IsEnabled = false;
                status.Visibility = Visibility.Collapsed;
                try { await run(); }
                catch (OperationCanceledException) { }
                catch { ShowStatus("加载失败"); }
                finally
                {
                    foreach (var b in buttons) b.IsEnabled = true;
                    if (tools.IsLoaded) refresh();
                }
            };
        }
        void ShowStatus(string key)
        {
            status.Text = L.Tr(key);
            status.Visibility = Visibility.Visible;
        }
        async Task<bool> Confirm(string title, UIElement body, string action)
        {
            var dialog = new ContentDialog {
                XamlRoot = tools.XamlRoot, Title = L.Tr(title), Content = body,
                PrimaryButtonText = L.Tr(action), CloseButtonText = L.Tr("取消")
            };
            return await dialog.ShowAsync() == ContentDialogResult.Primary;
        }
        async Task Browse(Uri? newIndex)
        {
            var entries = new List<RepositoryItem>();
            var failures = false;
            IReadOnlyList<Uri> urls = newIndex == null ? manager.RepositoryUrls : [newIndex];
            foreach (var url in urls)
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                timeout.CancelAfter(TimeSpan.FromSeconds(20));
                try
                {
                    var rows = await manager.CheckRepositoryAsync(url, timeout.Token);
                    entries.AddRange(rows.Where(item => newIndex != null || manager.IsRegistered(item.Key)));
                }
                catch when (!lifetime.IsCancellationRequested) { failures = true; }
            }
            lifetime.Token.ThrowIfCancellationRequested();
            if (entries.Count == 0)
            {
                ShowStatus(failures ? "加载失败" : "站点已是最新版本");
                return;
            }
            var items = new ListView { MaxHeight = 360, SelectionMode = ListViewSelectionMode.Multiple };
            foreach (var item in entries)
                items.Items.Add($"{item.Name} · {item.Key} · {item.Version} ({item.RepositoryUrl.Host})");
            if (newIndex == null)
                foreach (var row in items.Items) items.SelectedItems.Add(row);
            if (!await Confirm("第三方站点", items, newIndex == null ? "更新全部" : "安装")) return;
            var selected = items.SelectedItems.Select(row => entries[items.Items.IndexOf(row)]).ToList();
            foreach (var item in selected)
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                timeout.CancelAfter(TimeSpan.FromSeconds(30));
                try { await manager.InstallAsync(item, timeout.Token); }
                catch when (!lifetime.IsCancellationRequested) { failures = true; }
            }
            if (failures) ShowStatus("部分站点更新失败");
            if (selected.Count > 0) await CountUpdates();
        }
        AddAction("添加站点", async () =>
        {
            var address = new TextBox { PlaceholderText = "https://…/index.json" };
            if (await Confirm("添加站点", address, "确定"))
                await Browse(new Uri(address.Text.Trim(), UriKind.Absolute));
        });
        AddAction("第三方站点更新", () => Browse(null));
        AddAction("批量操作", async () =>
        {
            var available = manager.AllSources;
            var list = new ListView { MaxHeight = 320, SelectionMode = ListViewSelectionMode.Multiple };
            foreach (var site in available) list.Items.Add($"{site.Manifest.Name} ({site.Key})");
            var operation = new ComboBox { HorizontalAlignment = HorizontalAlignment.Stretch };
            foreach (var label in new[] { "启用", "停用", "置顶", "置底", "选择分类", "卸载" })
                operation.Items.Add(L.Tr(label));
            operation.SelectedIndex = 0;
            var domains = AppSettings.Instance.DomainOrder.ToArray();
            var picker = new ComboBox {
                ItemsSource = domains.Select(x => L.DomainDisplayName(x)).ToArray(), SelectedIndex = 0,
                Visibility = Visibility.Collapsed, HorizontalAlignment = HorizontalAlignment.Stretch
            };
            operation.SelectionChanged += (_, _) =>
                picker.Visibility = operation.SelectedIndex == 4 ? Visibility.Visible : Visibility.Collapsed;
            var content = new StackPanel { Spacing = 8, Children = { operation, picker, list } };
            if (!await Confirm("批量操作", content, "确定") || list.SelectedItems.Count == 0) return;
            var keys = list.SelectedItems.Select(row => available[list.Items.IndexOf(row)].Key).ToHashSet();
            switch (operation.SelectedIndex)
            {
                case 0:
                case 1:
                    foreach (var key in keys) await manager.SetSourceEnabledAsync(key, operation.SelectedIndex == 0);
                    break;
                case 2:
                case 3:
                    manager.ResetLatencyOrder();
                    await manager.SaveOrderAsync(available.OrderBy(s => keys.Contains(s.Key) == (operation.SelectedIndex == 3))
                        .Select(s => s.Key).ToList());
                    break;
                case 4 when picker.SelectedIndex >= 0:
                    foreach (var key in keys) await manager.SetCategoryAsync(key, domains[picker.SelectedIndex]);
                    break;
                case 5:
                    var uninstall = available.Where(s => !s.IsBuiltIn && keys.Contains(s.Key)).ToList();
                    if (uninstall.Count == 0) { ShowStatus("第三方站点"); break; }
                    var names = new ListView { MaxHeight=320, ItemsSource=uninstall.Select(s => s.Manifest.Name).ToList() };
                    if (await Confirm("卸载所选第三方站点？", names, "卸载"))
                        foreach (var site in uninstall) await manager.UninstallAsync(site.Key);
                    break;
            }
        });
        tools.Children.Add(updates);
        return new ScrollViewer {
            HorizontalScrollMode=ScrollMode.Enabled, HorizontalScrollBarVisibility=ScrollBarVisibility.Auto,
            VerticalScrollMode=ScrollMode.Disabled, VerticalScrollBarVisibility=ScrollBarVisibility.Disabled,
            Content=tools
        };
    }
}
