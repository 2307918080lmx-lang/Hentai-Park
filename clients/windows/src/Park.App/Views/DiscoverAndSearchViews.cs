using System.Text.Json.Nodes;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Engine.Sources;
using Park.Library;

namespace Park.App.Views;

public static class DiscoverAndSearchViews
{
    public static FrameworkElement CreateDiscoverView(
        string? activeDomain,
        WorkNavigationCallbacks callbacks,
        Action<string?> onSelectDomain,
        Action<InstalledSourceRecord, string?> onOpenSource,
        Action onOpenRankings,
        Action onOpenReverseSearch,
        Action<HistoryDomainScope?> onOpenHistory,
        Action<string, string> onReferenceSearch,
        Action<string, string> onDomainSearch,
        Action<InstalledSourceRecord>? onSearchSource = null)
    {
        var c = ParkTheme.Current;
        var rootScroll = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        var contentStack = new StackPanel { Spacing = 20, Padding = new Thickness(24, 18, 24, 36) };

        // 1. Page Header + Quick Tools (Rankings & Reverse Image Search)
        var headerGrid = new Grid();
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var titleText = activeDomain is null ? L.Tr("发现") : L.DomainDisplayName(activeDomain);
        headerGrid.Children.Add(ParkKit.SerifHeader(titleText, 28));

        var toolsRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, VerticalAlignment = VerticalAlignment.Center };
        var reloadShelves = new List<Action>();
        toolsRow.Children.Add(ParkKit.TonalButton(L.Tr("刷新"), "\uE72C", onClick: () =>
        {
            foreach (var reload in reloadShelves.ToArray()) reload();
        }));
        var titles = new DiscoveryTitles();
        toolsRow.Children.Add(titles.Controls);
        toolsRow.Children.Add(ParkKit.TonalButton(L.Tr("排行榜"), "\uE8CB", onClick: onOpenRankings));
        toolsRow.Children.Add(ParkKit.TonalButton(L.Tr("图片反搜"), "\uE722", onClick: onOpenReverseSearch));
        Grid.SetColumn(toolsRow, 1);
        headerGrid.Children.Add(toolsRow);
        contentStack.Children.Add(headerGrid);

        // 2. Dual Dimension & Media Filters (aligned with ANDROID.md: 内容范围 + 媒体类型)
        var filterBar = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 12 };

        var dimCombo = new ComboBox { Header = L.Tr("内容范围"), MinWidth = 160 };
        var dimItems = new (string Key, string Label)[]
        {
            ("all", L.Tr("全部")),
            ("twoD", L.Tr("二次元")),
            ("threeD", L.Tr("三次元")),
        };
        foreach (var d in dimItems) dimCombo.Items.Add(new ComboBoxItem { Content = d.Label, Tag = d.Key });
        dimCombo.SelectedIndex = Math.Max(0, Array.FindIndex(dimItems, x => x.Key == AppSettings.Instance.HomeDimension));

        var mediaCombo = new ComboBox { Header = L.Tr("媒体类型"), MinWidth = 160 };
        var mediaItems = new (string Key, string Label)[]
        {
            ("all", L.Tr("全部")),
            ("image", L.Tr("图片")),
            ("video", L.Tr("视频")),
            ("other", L.Tr("其他")),
        };
        foreach (var m in mediaItems) mediaCombo.Items.Add(new ComboBoxItem { Content = m.Label, Tag = m.Key });
        mediaCombo.SelectedIndex = Math.Max(0, Array.FindIndex(mediaItems, x => x.Key == AppSettings.Instance.HomeMedia));

        filterBar.Children.Add(dimCombo);
        filterBar.Children.Add(mediaCombo);
        contentStack.Children.Add(filterBar);

        // 3. Horizontal Domain Capsule Strip
        var domainStripScroll = new ScrollViewer
        {
            HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
            VerticalScrollBarVisibility = ScrollBarVisibility.Disabled,
            HorizontalScrollMode = ScrollMode.Enabled,
            VerticalScrollMode = ScrollMode.Disabled,
        };
        var domainRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, Padding = new Thickness(0, 2, 0, 6) };
        domainRow.Children.Add(ParkKit.TonalButton(L.Tr("全部"), selected: activeDomain is null, onClick: () => onSelectDomain(null)));

        var visibleDomains = FilterDomains(AppSettings.Instance.DomainOrder, AppSettings.Instance.HomeDimension, AppSettings.Instance.HomeMedia);
        foreach (var dom in visibleDomains)
        {
            var captured = dom;
            domainRow.Children.Add(ParkKit.TonalButton(
                L.DomainDisplayName(captured),
                selected: activeDomain == captured,
                onClick: () => onSelectDomain(captured)));
        }
        domainStripScroll.Content = domainRow;
        contentStack.Children.Add(domainStripScroll);
        if (activeDomain != null)
        {
            var search = new AutoSuggestBox
            {
                Header = L.Tr("搜索") + " · " + L.DomainDisplayName(activeDomain),
                QueryIcon = new SymbolIcon(Symbol.Find),
                HorizontalAlignment = HorizontalAlignment.Stretch,
                MaxWidth = 640,
            };
            search.QuerySubmitted += (_, query) =>
            {
                onDomainSearch(query.QueryText?.Trim()??"", activeDomain);
            };
            contentStack.Children.Add(search);
        }

        dimCombo.SelectionChanged += (_, _) =>
        {
            if (dimCombo.SelectedItem is ComboBoxItem ci && ci.Tag is string k && k != AppSettings.Instance.HomeDimension)
            {
                AppSettings.Instance.HomeDimension = k;
                onSelectDomain(null);
            }
        };
        mediaCombo.SelectionChanged += (_, _) =>
        {
            if (mediaCombo.SelectedItem is ComboBoxItem ci && ci.Tag is string k && k != AppSettings.Instance.HomeMedia)
            {
                AppSettings.Instance.HomeMedia = k;
                onSelectDomain(null);
            }
        };

        // 4. Continue Reading / Watching Shelf (from real SQLite History)
        var continueHost = new StackPanel { Spacing = 10 };
        contentStack.Children.Add(continueHost);

        // 5. Domain-Grouped Source Shelves
        var interests = AppSettings.Instance.HomeCategories;
        var targetDomains = activeDomain is not null ? [activeDomain] :
            visibleDomains.Where(d => interests.Count == 0 || interests.Contains(d)).ToList();
        var historyScope = PublicContract.Categories.All(targetDomains.Contains) ? null :
            new HistoryDomainScope(targetDomains, AppHost.Instance.Sources.AllSources.ToDictionary(s => s.Key, s => s.Manifest.Category));
        _ = PopulateContinueShelfAsync(continueHost, callbacks, historyScope, () => onOpenHistory(historyScope), titles);
        var allSources = AppHost.Instance.Sources.AllSources
            .Where(s => s.Enabled && !s.Manifest.Capabilities.MetadataOnly && !s.Manifest.Capabilities.RankingOnly && !s.Manifest.Capabilities.ReverseSearch)
            .ToList();

        var anyRendered = false;
        foreach (var dom in targetDomains)
        {
            var domSources = allSources.Where(s => s.Manifest.Category == dom).ToList();
            var catalogs = AppHost.Instance.Sources.AllSources.Where(s => s.Enabled && s.Manifest.OffersReference(dom)).ToList();
            if (domSources.Count == 0 && catalogs.Count == 0) continue;
            anyRendered = true;

            var sectionBox = new StackPanel { Spacing = 12 };
            var secHeader = new Grid();
            secHeader.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            secHeader.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            secHeader.Children.Add(new TextBlock
            {
                Text = L.DomainDisplayName(dom),
                FontFamily = ParkTheme.SerifFont,
                FontSize = 20,
                FontWeight = FontWeights.SemiBold,
                Foreground = c.OnSurface,
            });

            if (activeDomain is null)
            {
                var capturedDom = dom;
                var enterBtn = ParkKit.TonalButton($"{L.DomainDisplayName(dom)} ({domSources.Count})", "\uE76C", onClick: () => onSelectDomain(capturedDom));
                Grid.SetColumn(enterBtn, 1);
                secHeader.Children.Add(enterBtn);
            }
            sectionBox.Children.Add(secHeader);

            if (domSources.Count != 0)
            {
                var prefs = AppSettings.Instance;
                var sites = new StackPanel { Spacing = 8 };
                var error = new TextBlock { TextWrapping = TextWrapping.Wrap };
                sectionBox.Children.Add(error);
                if (activeDomain is null && domSources.Count > 1)
                {
                    var siteTools = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                    var choice = new ComboBox { Header = L.Tr("选择展示站点"), DisplayMemberPath = "Manifest.Name", ItemsSource = domSources, SelectedIndex = 0 };
                    var expand = new CheckBox { Content = L.Tr("展开"), IsChecked = prefs.IsDomainExpanded(dom) };
                    choice.SelectionChanged += async (_, _) =>
                    {
                        if (choice.SelectedItem is not InstalledSourceRecord selected) return;
                        var ordered = AppHost.Instance.Sources.AllSources.Select(s => s.Key).ToList();
                        int first = ordered.FindIndex(k => domSources.Any(s => s.Key == k));
                        if (first < 0 || first == ordered.IndexOf(selected.Key)) return;
                        ordered.Remove(selected.Key);
                        ordered.Insert(first, selected.Key);
                        try { await AppHost.Instance.Sources.SaveOrderAsync(ordered); error.Text = ""; DrawSites(); }
                        catch { error.Text = L.Tr("保存失败，请重试"); }
                    };
                    expand.Click += (_, _) => { prefs.ExpandDomain(dom, expand.IsChecked == true); DrawSites(); };
                    siteTools.Children.Add(choice);
                    siteTools.Children.Add(expand);
                    sectionBox.Children.Add(siteTools);
                }
                sectionBox.Children.Add(sites);
                void DrawSites()
                {
                    sites.Children.Clear();
                    var ordered = AppHost.Instance.Sources.AllSources.Where(s => domSources.Any(d => d.Key == s.Key));
                    foreach (var src in activeDomain is null && !prefs.IsDomainExpanded(dom) ? ordered.Take(1) : ordered)
                    {
                        var tile = BuildSourceEntryTile(src, () => onOpenSource(src, null));
                        sites.Children.Add(tile);
                        var menu = new MenuFlyout();
                        menu.Items.Add(PluginSettings.MenuItem(tile, src));
                        SiteAccountDialog.Attach(menu, tile, src);
                        tile.ContextFlyout = menu;
                        if (src.Manifest.Capabilities.Search && onSearchSource != null)
                        {
                            var searchSite = new MenuFlyoutItem { Text = L.Tr("在此站点搜索") };
                            searchSite.Click += (_, _) => onSearchSource(src);
                            menu.Items.Add(searchSite);
                        }
                        if (!src.Manifest.Capabilities.Feed) continue;
                        var works = new ContentControl { HorizontalContentAlignment = HorizontalAlignment.Stretch };
                        sites.Children.Add(works);
                        var toggle = new MenuFlyoutItem();
                        void ApplyVisibility()
                        {
                            bool visible = prefs.ShowsHomeWorks(src.Key);
                            toggle.Text = L.Tr(visible ? "隐藏该站点的作品并停止自动加载" : "显示该站点的作品并自动加载");
                            works.Content = visible && !prefs.DataSavingMode ? DiscoveryFeed.Create(src.Key, callbacks, titles, reloadShelves) : null;
                        }
                        toggle.Click += (_, _) => { prefs.ShowHomeWorks(src.Key, !prefs.ShowsHomeWorks(src.Key)); ApplyVisibility(); };
                        menu.Items.Insert(0, toggle);
                        ApplyVisibility();
                    }
                }
                DrawSites();
            }
            if (catalogs.Count > 0)
            {
                var panel = new StackPanel { Spacing = 8 };
                var search = new AutoSuggestBox
                {
                    PlaceholderText = L.Tr(dom == "jav" ? "搜索番号、作品名或演员" : "搜索作品名、标签或作者"),
                    QueryIcon = new SymbolIcon(Symbol.Find),
                };
                search.QuerySubmitted += (_, args) =>
                {
                    var term = args.QueryText.Trim();
                    if (term.Length > 0) onReferenceSearch(term, dom);
                };
                panel.Children.Add(search);
                foreach (var source in catalogs)
                    panel.Children.Add(ParkKit.TonalButton(source.Manifest.Name, onClick: () => onOpenSource(source, dom)));
                sectionBox.Children.Add(new Expander { Header = L.Tr("作品资料"), Content = panel });
            }
            contentStack.Children.Add(sectionBox);
        }

        if (!anyRendered)
        {
            contentStack.Children.Add(ParkKit.EmptyState(
                "\uE721",
                L.Tr("没有结果"),
                L.Tr("可切换分类，或通过站点入口浏览和搜索")));
        }

        rootScroll.Content = contentStack;
        return rootScroll;
    }

    public static FrameworkElement CreateSourceBrowseView(
        string sourceKey,
        string? initialKeyword,
        WorkNavigationCallbacks callbacks,
        MainWindow window,
        JsonObject? initialFilters = null, string? link = null, WorkPage? initialPage = null, string? category = null,
        bool focusSearch = false)
    {
        var c = ParkTheme.Current;
        var rec = AppHost.Instance.Sources.GetSource(sourceKey);
        if (rec is null)
            return ParkKit.EmptyState("\uE783", L.Tr("内容不存在"), sourceKey);

        var pageGrid = new Grid { Padding = new Thickness(24, 18, 24, 18), RowSpacing = 14 };
        pageGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        pageGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        pageGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        // Top source header + in-source search + layout toggle
        var topGrid = new Grid { ColumnSpacing = 12 };
        topGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        topGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(280) });
        topGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var brandStack = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, VerticalAlignment = VerticalAlignment.Center };
        var avatarColor = ParkTheme.SourceBrush(rec.Manifest.Color, c.Primary);
        brandStack.Children.Add(new Border
        {
            Width = 34,
            Height = 34,
            CornerRadius = new CornerRadius(8),
            Background = avatarColor,
            Child = new TextBlock
            {
                Text = rec.Manifest.Name[..1].ToUpperInvariant(),
                FontWeight = FontWeights.SemiBold,
                Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(255, 255, 255, 255)),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            },
        });
        var nameCol = new StackPanel();
        nameCol.Children.Add(ParkKit.SerifHeader(rec.Manifest.Name, 22));
        if (!string.IsNullOrEmpty(rec.Manifest.Description))
        {
            nameCol.Children.Add(new TextBlock
            {
                Text = L.TranslatePlugin(rec.Manifest.I18n, rec.Manifest.Description),
                FontSize = 12,
                Foreground = c.OnSurfaceVariant,
            });
        }
        brandStack.Children.Add(nameCol);
        topGrid.Children.Add(brandStack);

        var isListLayout = rec.Manifest.BrowseLayout == "list" || rec.Manifest.Type is "novel" or "article";
        var reference = rec.Manifest.Capabilities.MetadataOnly || rec.Manifest.Capabilities.RankingOnly && rec.Manifest.Capabilities.MetadataDetail;
        var currentKeyword = initialKeyword ?? string.Empty;
        var currentFeed = rec.Manifest.DefaultFeed ?? rec.Manifest.Feeds.FirstOrDefault()?.Key;
        var currentPage = 0;
        var searching = link is not null || !string.IsNullOrWhiteSpace(currentKeyword) || initialFilters?.Count > 0;
        string? currentCursor = null;

        string FilterScope() => new JsonArray(sourceKey, searching ? null : currentFeed).ToJsonString();
        var settings = AppSettings.Instance;
        var preset = initialPage == null ? settings.RememberedFilters(FilterScope()) ?? new JsonObject() : new JsonObject();
        if (initialFilters is { Count: > 0 })
        {
            preset = (JsonObject)preset.DeepClone();
            var filters = preset["filters"] as JsonObject;
            if (filters is null) preset["filters"] = filters = new JsonObject();
            foreach (var pair in initialFilters) filters[pair.Key] = pair.Value?.DeepClone();
        }
        int requestGeneration = 0;
        bool pageLoading = false;
        CancellationTokenSource? pageRequest = null;
        CancellationTokenSource? randomRequest = null;
        bool completedFirstPage = false;
        Task<bool> Review(Uri uri, bool replay, CancellationToken ct) => SiteReview.ShowAsync(pageGrid, window, uri, replay, ct);

        var searchBox = new AutoSuggestBox
        {
            Text = currentKeyword,
            PlaceholderText = L.Tr("搜索"),
            QueryIcon = new SymbolIcon(Symbol.Find),
            VerticalAlignment = VerticalAlignment.Center,
            Visibility = link is null && (rec.Manifest.Capabilities.Search || reference && rec.Manifest.Capabilities.MetadataSearch) ? Visibility.Visible : Visibility.Collapsed,
        };
        var searchTools=new Grid{ColumnSpacing=4,Visibility=searchBox.Visibility};
        searchTools.ColumnDefinitions.Add(new(){Width=new GridLength(1,GridUnitType.Star)});
        searchTools.ColumnDefinitions.Add(new(){Width=GridLength.Auto});searchTools.Children.Add(searchBox);
        var recent=new Button {Content=new SymbolIcon(Symbol.Clock)};
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(recent,L.Tr("最近搜索"));
        ToolTipService.SetToolTip(recent,L.Tr("最近搜索"));
        recent.Click+=(_,_)=>window.NavigatePrimary(()=>new ScrollViewer {Content=new ScopedSearchHistory(window,null,"",false,sourceKey)
            {Padding=new Thickness(24)}},true,pageGrid);
        Grid.SetColumn(recent,1);searchTools.Children.Add(recent);Grid.SetColumn(searchTools,1);topGrid.Children.Add(searchTools);

        var layoutToggleBtn = ParkKit.TonalButton(
            isListLayout ? L.Tr("切换为卡片") : L.Tr("切换为单行列表"),
            isListLayout ? "\uF0E2" : "\uE8FD");
        Grid.SetColumn(layoutToggleBtn, 2);
        if (!reference) topGrid.Children.Add(layoutToggleBtn);
        pageGrid.Children.Add(topGrid);

        // Feed tabs strip
        var feedStrip = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        Grid.SetRow(feedStrip, 1);
        pageGrid.Children.Add(feedStrip);

        // Content stage
        var resultsScroll = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        Grid.SetRow(resultsScroll, 2);
        pageGrid.Children.Add(resultsScroll);

        var cachedItems = new List<WorkItem>();
        var hasNextPage = false;

        string? nextPageError = null;
        StackPanel? currentContainer = null;
        GridView? currentGrid = null;
        StackPanel? footerPanel = null;
        SourceError? nextVerification = null;

        bool MatchesDate(WorkItem work)
        {
            var from = preset["start"]?.ToString();
            var to = preset["end"]?.ToString();
            if (from is null && to is null) return true;
            if (!DateTimeOffset.TryParse(work.Uploaded, out var date)) return false;
            var day = date.LocalDateTime.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);
            return (from is null || string.CompareOrdinal(day, from) >= 0) &&
                   (to is null || string.CompareOrdinal(day, to) <= 0);
        }

        void UpdateFooter()
        {
            if (footerPanel is null) return;
            footerPanel.Children.Clear();
            if (!hasNextPage)
            {
                footerPanel.Visibility = Visibility.Collapsed;
                return;
            }
            footerPanel.Visibility = Visibility.Visible;
            if (nextPageError is not null)
                footerPanel.Children.Add(new TextBlock { Text = nextPageError, TextWrapping = TextWrapping.Wrap });
            var moreBtn = VerificationView.Action(nextVerification, verified => LoadPageAsync(true, verified))
                ?? ParkKit.TonalButton(L.Tr(nextPageError is null ? "加载更多" : "重试"), "\uE74B", onClick: () => _ = LoadPageAsync(append: true));
            moreBtn.HorizontalAlignment = HorizontalAlignment.Center;
            footerPanel.Children.Add(moreBtn);
        }

        void AddItemToCurrentView(WorkItem item)
        {
            if (reference)
                currentContainer!.Children.Insert(currentContainer.Children.Count - 1,
                    ParkKit.TonalButton(item.Title, onClick: () => callbacks.OpenWork(item, false)));
            else if (isListLayout)
                currentContainer!.Children.Insert(currentContainer.Children.Count - 1,
                    WorkCardBuilder.CreateListRow(item, callbacks));
            else
                currentGrid!.Items.Add(WorkCardBuilder.CreateCard(item, callbacks));
        }

        void RenderItems()
        {
            currentContainer = null;
            currentGrid = null;
            footerPanel = null;
            var visible = cachedItems.Where(w => MatchesDate(w) && !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)).ToList();
            if (visible.Count == 0 && !hasNextPage)
            {
                resultsScroll.Content = ParkKit.EmptyState("\uE721", L.Tr("没有结果"), rec.Manifest.Name);
                return;
            }

            currentContainer = new StackPanel { Spacing = 14, Padding = new Thickness(0, 4, 0, 28) };
            if (reference)
            {
                foreach (var item in visible)
                    currentContainer.Children.Add(ParkKit.TonalButton(item.Title, onClick: () => callbacks.OpenWork(item, false)));
            }
            else if (isListLayout)
            {
                foreach (var w in visible)
                    currentContainer.Children.Add(WorkCardBuilder.CreateListRow(w, callbacks));
            }
            else
            {
                currentGrid = new GridView { SelectionMode = ListViewSelectionMode.None, IsItemClickEnabled = false };
                foreach (var w in visible)
                    currentGrid.Items.Add(WorkCardBuilder.CreateCard(w, callbacks));
                currentContainer.Children.Add(currentGrid);
            }

            footerPanel = new StackPanel { Spacing = 10 };
            currentContainer.Children.Add(footerPanel);
            UpdateFooter();

            resultsScroll.Content = currentContainer;
        }

        void ShowPage(WorkPage page, int number, bool append = false)
        {
            currentPage = number;
            completedFirstPage = true;
            currentCursor = page.Cursor;
            hasNextPage = page.HasNext;
            var added = new List<WorkItem>(page.Items.Count);
            added.AddRange(page.Items);
            foreach (var section in page.Sections) added.AddRange(section.Items);
            cachedItems.AddRange(added);
            if (append && currentContainer is not null && (reference || isListLayout || currentGrid is not null))
            {
                foreach (var item in added)
                {
                    if (MatchesDate(item) && !AppHost.Instance.CurrentBlockEngine.IsBlocked(item))
                        AddItemToCurrentView(item);
                }
                UpdateFooter();
            }
            else
            {
                RenderItems();
            }
        }

        async Task LoadPageAsync(bool append, SiteVerification? resume = null)
        {
            if (append && pageLoading) return;
            pageRequest?.Cancel();
            using var request = new CancellationTokenSource();
            pageRequest = request;
            pageLoading = true;
            var generation = ++requestGeneration;
            var requestedPage = append ? currentPage + 1 : 1;
            nextPageError = null;
            nextVerification = null;
            if (!append)
            {
                currentPage = 0;
                completedFirstPage = false;
                hasNextPage = false;
                currentCursor = null;
                cachedItems.Clear();
                resultsScroll.Content = new ProgressRing { IsActive = true, Width = 36, Height = 36, Margin = new Thickness(0, 48, 0, 0) };
            }

            try
            {
                if (!searching && settings.DataSavingLevel == "super")
                {
                    resultsScroll.Content = ParkKit.EmptyState("\uE721", L.Tr("超级省流"), L.Tr("请先输入搜索关键词"));
                    completedFirstPage = true;
                    return;
                }
                if (reference && !rec.Manifest.Capabilities.Feed && !searching)
                {
                    resultsScroll.Content = ParkKit.EmptyState("\uE721", L.Tr("搜索作品资料"), L.Tr("请先输入搜索关键词"));
                    completedFirstPage = true;
                    return;
                }
                var page = link is not null ? await AppHost.Instance.Sources.SearchLinkAsync(sourceKey, link, requestedPage, currentCursor, request.Token, Review, resume) : searching
                    ? await AppHost.Instance.Sources.SearchSourceAsync(sourceKey, currentKeyword, requestedPage, currentCursor, preset["filters"] as JsonObject, request.Token, Review, category, resume, manualVerification: true)
                    : await AppHost.Instance.Sources.FetchFeedAsync(sourceKey, currentFeed, requestedPage, currentCursor, preset["filters"] as JsonObject, request.Token, resume);
                if (generation != requestGeneration || request.IsCancellationRequested) return;

                ShowPage(page, requestedPage, append);
            }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (SourceError se)
            {
                var translated = L.TranslatePlugin(rec.Manifest.I18n, se.RawMessage, se.Params);
                ShowFailure(translated, se.Verification != null ? rec.Manifest.Name : rec.Manifest.VpnHint ? "VPN / Proxy" : se.Code, se);
            }
            catch (Exception ex)
            {
                ShowFailure(ex.Message, rec.Manifest.Name);
            }
            finally
            {
                if (pageRequest == request) pageRequest = null;
                if (generation == requestGeneration) pageLoading = false;
            }

            void ShowFailure(string message, string detail, SourceError? failure = null)
            {
                if (generation != requestGeneration) return;
                if (append)
                {
                    nextPageError = message;
                    nextVerification = failure?.Verification != null ? failure : null;
                    if (footerPanel is not null) UpdateFooter();
                    else RenderItems();
                    return;
                }
                var retry = VerificationView.Action(failure, verified => LoadPageAsync(false, verified))
                    ?? ParkKit.PrimaryButton(L.Tr("重试"), "\uE72C", () => _ = LoadPageAsync(false));
                resultsScroll.Content = ParkKit.EmptyState("\uE783", message, detail, retry);
            }
        }

        async Task EditFiltersAsync()
        {
            var scope = FilterScope();
            var filters = preset["filters"]?.DeepClone() as JsonObject ?? new JsonObject();
            var fields = new StackPanel { Spacing = 8 };
            var definitions = !searching
                ? rec.Manifest.Feeds.FirstOrDefault(f => f.Key == currentFeed)?.Options
                : rec.Manifest.SearchFilters;
            foreach (var option in definitions ?? [])
            {
                if (option.Dynamic || option.DependsOn?.Count > 0) continue;
                var label = L.TranslatePlugin(rec.Manifest.I18n, option.Label);
                if (option.Type == "select" && option.Values.Count > 0)
                {
                    var combo = new ComboBox { Header = label, HorizontalAlignment = HorizontalAlignment.Stretch };
                    foreach (var choice in option.Values)
                        combo.Items.Add(new ComboBoxItem { Content = L.TranslatePlugin(rec.Manifest.I18n, choice.Label), Tag = choice.Value });
                    combo.SelectedItem = combo.Items.Cast<ComboBoxItem>().FirstOrDefault(item =>
                        (string)item.Tag == (filters[option.Key]?.ToString() ?? option.DefaultValue));
                    combo.SelectionChanged += (_, _) => { if (combo.SelectedItem is ComboBoxItem selected) filters[option.Key] = (string)selected.Tag; };
                    fields.Children.Add(combo);
                }
                else if (option.Type == "number" && option.Minimum is double min && option.Maximum is double max && max > min && option.Step > 0)
                {
                    var culture = System.Globalization.CultureInfo.InvariantCulture;
                    var slider = new Slider { Minimum = min, Maximum = max, StepFrequency = option.Step, SmallChange = option.Step };
                    slider.Value = double.TryParse(filters[option.Key]?.ToString() ?? option.DefaultValue, culture, out var initial)
                        ? Math.Clamp(initial, min, max) : min;
                    var digits = option.Step.ToString(culture).Split('.').ElementAtOrDefault(1)?.Length ?? 0;
                    var heading = new Grid();
                    heading.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                    heading.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                    heading.Children.Add(new TextBlock { Text = label });
                    var number = new TextBlock { Text = slider.Value.ToString($"F{digits}") };
                    Grid.SetColumn(number, 1);
                    heading.Children.Add(number);
                    Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(slider, label);
                    slider.ValueChanged += (_, args) => {
                        number.Text = args.NewValue.ToString($"F{digits}");
                        filters[option.Key] = Math.Round(args.NewValue, digits);
                    };
                    fields.Children.Add(heading);
                    fields.Children.Add(slider);
                }
                else if (option.Type == "number")
                {
                    var input = new NumberBox { Header = label, Minimum = option.Minimum ?? 0,
                        Maximum = option.Maximum ?? double.MaxValue, SmallChange = 1,
                        SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Compact };
                    if (double.TryParse(filters[option.Key]?.ToString() ?? option.DefaultValue,
                        System.Globalization.CultureInfo.InvariantCulture, out var initial) && initial != 0) input.Value = initial;
                    input.ValueChanged += (_, args) => {
                        if (double.IsNaN(args.NewValue)) filters.Remove(option.Key);
                        else filters[option.Key] = Math.Truncate(args.NewValue);
                    };
                    fields.Children.Add(input);
                }
                else if (option.Type == "text")
                {
                    var input = new TextBox { Header = label, Text = filters[option.Key]?.ToString() ?? option.DefaultValue };
                    input.TextChanged += (_, _) => filters[option.Key] = input.Text;
                    fields.Children.Add(input);
                }
            }
            CalendarDatePicker DateField(string key, string label)
            {
                var picker = new CalendarDatePicker { Header = L.Tr(label) };
                if (DateTimeOffset.TryParse(preset[key]?.ToString(), out var date)) picker.Date = date;
                fields.Children.Add(picker);
                return picker;
            }
            var from = DateField("start", "起始日期");
            var to = DateField("end", "结束日期");
            fields.Children.Add(ParkKit.TonalButton(L.Tr("清除日期"), onClick: () => { from.Date = null; to.Date = null; }));
            var remember = new CheckBox { Content = L.Tr("记住筛选项"), IsChecked = settings.RememberedFilters(scope) is not null };
            fields.Children.Add(remember);
            var dialog = new ContentDialog {
                Title = L.Tr("筛选"), XamlRoot = pageGrid.XamlRoot,
                Content = new ScrollViewer { Content = fields },
                PrimaryButtonText = L.Tr("应用筛选"), CloseButtonText = L.Tr("取消")
            };
            void Validate() => dialog.IsPrimaryButtonEnabled = from.Date is null || to.Date is null || from.Date <= to.Date;
            from.DateChanged += (_, _) => Validate();
            to.DateChanged += (_, _) => Validate();
            if (await dialog.ShowAsync() != ContentDialogResult.Primary || scope != FilterScope()) return;
            preset = new JsonObject { ["filters"] = filters, ["common"] = new JsonObject() };
            if (from.Date is { } start) preset["start"] = start.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);
            if (to.Date is { } end) preset["end"] = end.ToString("yyyy-MM-dd", System.Globalization.CultureInfo.InvariantCulture);
            settings.RememberFilters(scope, remember.IsChecked == true ? preset : null);
            await LoadPageAsync(false);
        }

        void RebuildFeedTabs()
        {
            feedStrip.Children.Clear();
            if (link is not null) return;
            feedStrip.Children.Add(ParkKit.TonalButton(L.Tr("筛选"), "\uE71C", onClick: () => _ = EditFiltersAsync()));
            if (rec.Manifest.Capabilities.Album)
            {
                feedStrip.Children.Add(ParkKit.TonalButton(
                    L.Tr("打开相册"), "\uE91B",
                    onClick: () => window.NavigatePrimary(
                        () => AlbumViews.Create(sourceKey, callbacks, window, searching ? new JsonObject {
                            ["search"] = new JsonObject { ["keyword"] = currentKeyword, ["filters"] = preset["filters"]?.DeepClone() ?? new JsonObject(),
                                ["common"] = preset["common"]?.DeepClone() ?? new JsonObject() }
                        } : new JsonObject {
                            ["feed"] = currentFeed ?? "latest",
                            ["options"] = preset["filters"]?.DeepClone() ?? new JsonObject(),
                            ["common"] = preset["common"]?.DeepClone() ?? new JsonObject()
                        }), recordHistory: true, returnView: pageGrid)));
            }
            if (rec.Manifest.Capabilities.Random)
            {
                var random = ParkKit.TonalButton(L.Tr("随机一部"));
                random.Click += async (_, _) =>
                {
                    randomRequest?.Cancel();
                    using var request = new CancellationTokenSource();
                    randomRequest = request;
                    random.IsEnabled = false;
                    try
                    {
                        var work = await AppHost.Instance.Sources.RandomWorkAsync(sourceKey, request.Token, Review);
                        if (!request.IsCancellationRequested) callbacks.OpenWork(work, false);
                    }
                    catch (Exception) when (request.IsCancellationRequested) { }
                    catch (Exception)
                    {
                        var notice = new Flyout { Content = new TextBlock { Text = L.Tr("站点加载失败，请重试") } };
                        if (random.IsLoaded) notice.ShowAt(random);
                    }
                    finally
                    {
                        if (randomRequest == request) randomRequest = null;
                        random.IsEnabled = true;
                    }
                };
                feedStrip.Children.Add(random);
            }
            foreach (var f in rec.Manifest.Feeds)
            {
                var fKey = f.Key;
                var label = L.TranslatePlugin(rec.Manifest.I18n, f.Label);
                feedStrip.Children.Add(ParkKit.TonalButton(
                    label,
                    selected: !searching && currentFeed == fKey,
                    onClick: () =>
                    {
                        currentKeyword = string.Empty;
                        searchBox.Text = string.Empty;
                        currentFeed = fKey;
                        searching = false;
                        preset = settings.RememberedFilters(FilterScope()) ?? new JsonObject();
                        RebuildFeedTabs();
                        _ = LoadPageAsync(append: false);
                    }));
            }
        }

        layoutToggleBtn.Click += (_, _) =>
        {
            isListLayout = !isListLayout;
            if (cachedItems.Count > 0) RenderItems();
        };

        searchBox.QuerySubmitted += (sender, e) =>
        {
            var previousScope = FilterScope();
            currentKeyword = e.QueryText?.Trim() ?? string.Empty;
            searching = !string.IsNullOrWhiteSpace(currentKeyword);
            if(searching && !settings.Incognito) _=RememberQuery(currentKeyword,settings.BeginPlaybackHistory());
            if (FilterScope() != previousScope) preset = settings.RememberedFilters(FilterScope()) ?? new JsonObject();
            RebuildFeedTabs();
            _ = LoadPageAsync(append: false);
        };

        async Task RememberQuery(string term,AppSettings.PlaybackHistoryScope permission){
            try {await AppHost.Instance.Database.KeywordsAsync(["source",sourceKey],new Park.Native.Bindings.KeywordHistoryEdit.Remember(term),permission);}
            catch(Exception){if(pageGrid.IsLoaded&&settings.MaySavePlayback(permission))ToolTipService.SetToolTip(recent,L.Tr("保存失败，请重试"));}
        }
        RebuildFeedTabs();
        if (initialPage != null) ShowPage(initialPage, 1);
        pageGrid.Loaded += (_, _) =>
        {
            if (focusSearch)
            {
                focusSearch = false;
                completedFirstPage = true;
                searchBox.Focus(FocusState.Programmatic);
                resultsScroll.Content = ParkKit.EmptyState("\uE721", L.Tr("在此站点搜索"), L.Tr("请先输入搜索关键词"));
                return;
            }
            if (!completedFirstPage && !pageLoading) _ = LoadPageAsync(false);
        };
        pageGrid.Unloaded += (_, _) =>
        {
            requestGeneration++;
            pageRequest?.Cancel();
            randomRequest?.Cancel();
            pageLoading = false;
        };
        return pageGrid;
    }

    public static FrameworkElement CreateAggregateSearchView(string initialKeyword, WorkNavigationCallbacks callbacks, MainWindow window, string? category = null, bool metadataOnly = false,bool remember=false)
    {
        var c = ParkTheme.Current;
        var scroll = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
        var stack = new StackPanel { Spacing = 18, Padding = new Thickness(24, 18, 24, 36) };

        stack.Children.Add(ParkKit.SerifHeader(string.IsNullOrWhiteSpace(initialKeyword)?L.Tr("最近搜索"):$"{L.Tr("搜索")} · {initialKeyword}", 24));
        if(!metadataOnly)stack.Children.Add(new ScopedSearchHistory(window,category,initialKeyword,remember));

        var resultsHost = new StackPanel { Spacing = 20 };
        stack.Children.Add(resultsHost);
        scroll.Content = stack;
        if(string.IsNullOrWhiteSpace(initialKeyword))return scroll;

        var searchable = AppHost.Instance.Sources.AllSources
            .Where(s => s.Enabled && s.Manifest.Capabilities.MetadataOnly == metadataOnly && !s.Manifest.Capabilities.RankingOnly
                && (s.Manifest.Capabilities.Search || metadataOnly && s.Manifest.Capabilities.MetadataSearch))
            .Where(s => category is null || s.Manifest.Category == category)
            .ToList();

        var slots = new SemaphoreSlim(4);
        if (searchable.Count == 0) resultsHost.Children.Add(ParkKit.SerifHeader(L.Tr("没有结果"), 16));
        foreach (var src in searchable)
        {
            var groupBox = new StackPanel { Spacing = 8 };
            var statusTitle = new TextBlock
            {
                Text = $"{src.Manifest.Name} · …",
                FontFamily = ParkTheme.SansFont,
                FontSize = 15,
                FontWeight = FontWeights.SemiBold,
                Foreground = c.OnSurface,
            };
            groupBox.Children.Add(statusTitle);
            var rowScroll = new ScrollViewer
            {
                HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
                VerticalScrollBarVisibility = ScrollBarVisibility.Disabled,
            };
            groupBox.Children.Add(rowScroll);
            var reviewHost = new Grid();
            groupBox.Children.Add(reviewHost);
            resultsHost.Children.Add(groupBox);

            CancellationTokenSource? pending = null;
            bool complete = false;
            async Task LoadAsync(SiteVerification? resume = null)
            {
                if (pending != null || complete || !groupBox.IsLoaded) return;
                using var request = new CancellationTokenSource();
                pending = request;
                statusTitle.Text = $"{src.Manifest.Name} · …";
                rowScroll.Content = null;
                try
                {
                    await slots.WaitAsync(request.Token);
                    WorkPage page;
                    try
                    {
                        page = await AppHost.Instance.Sources.SearchSourceAsync(src.Key, initialKeyword, ct: request.Token, category: category,
                            review: (uri, replay, token) => SiteReview.ShowAsync(reviewHost, window, uri, replay, token),
                            resume: resume, manualVerification: true);
                    }
                    finally { slots.Release(); }
                    request.Token.ThrowIfCancellationRequested();
                    var visible = page.Items.Where(w => !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)).Take(12).ToList();
                    statusTitle.Text = $"{src.Manifest.Name} ({visible.Count})";
                    var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
                    foreach (var item in visible)
                        row.Children.Add(metadataOnly
                            ? ParkKit.TonalButton(item.Title, onClick: () => callbacks.OpenWork(item, false))
                            : WorkCardBuilder.CreateCard(item, callbacks, width: 156));
                    row.Children.Add(ParkKit.TonalButton(L.Tr("全部"), onClick: () =>
                        window.OpenSource(src.Key, initialKeyword, initialPage: page, category: category)));
                    rowScroll.Content = row;
                    complete = true;
                }
                catch (Exception) when (request.IsCancellationRequested) { }
                catch (Exception error)
                {
                    // 等候用户操作期间已归还并发名额，重读只替换本组结果。
                    var verify = VerificationView.Action(error, LoadAsync);
                    statusTitle.Text = src.Manifest.Name + " · " + (verify == null ? L.Tr("站点加载失败，请重试") : L.Tr("站点验证暂未完成"));
                    rowScroll.Content = verify ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = LoadAsync());
                }
                finally
                {
                    if (ReferenceEquals(pending, request))
                    {
                        pending = null;
                        reviewHost.Children.Clear();
                    }
                }
            }
            groupBox.Loaded += (_, _) => _ = LoadAsync();
            groupBox.Unloaded += (_, _) => { pending?.Cancel(); pending = null; reviewHost.Children.Clear(); };
        }

        return scroll;
    }

    public static FrameworkElement CreateReverseSearchView(MainWindow host) => new ReverseImageSearchView(host);

    public static FrameworkElement CreateRankingsView(WorkNavigationCallbacks callbacks)
    {
        var stack = new StackPanel { Spacing = 16, Padding = new Thickness(24, 18, 24, 36) };
        stack.Children.Add(ParkKit.SerifHeader(L.Tr("排行榜"), 26));

        var rankingSources = AppHost.Instance.Sources.AllSources
            .Where(s => s.Enabled && s.Manifest.Capabilities.Rankings)
            .ToList();

        if (rankingSources.Count == 0)
        {
            stack.Children.Add(ParkKit.EmptyState("\uE8CB", L.Tr("排行榜"), L.Tr("没有结果")));
            return new ScrollViewer { Content = stack };
        }

        var rows = rankingSources.Select(s =>
        {
            var g = new Grid();
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            g.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            g.Children.Add(new TextBlock
            {
                Text = $"{s.Manifest.Name} · {L.DomainDisplayName(s.Manifest.Category)}",
                VerticalAlignment = VerticalAlignment.Center,
            });
            var openBtn = ParkKit.TonalButton(L.Tr("详情"), onClick: () => callbacks.SearchTagInSource?.Invoke(s.Key, string.Empty, null));
            Grid.SetColumn(openBtn, 1);
            g.Children.Add(openBtn);
            return (UIElement)g;
        });

        stack.Children.Add(ParkKit.RowGroupCard(L.Tr("排行榜"), rows));
        return new ScrollViewer { Content = stack };
    }

    private static Button BuildSourceEntryTile(InstalledSourceRecord src, Action onClick)
    {
        var c = ParkTheme.Current;
        var brand = ParkTheme.SourceBrush(src.Manifest.Color, c.Primary);

        var row = new Grid { Width = 256, ColumnSpacing = 12, Padding = new Thickness(12, 10, 12, 10) };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        row.Children.Add(new Border
        {
            Width = 36,
            Height = 36,
            CornerRadius = new CornerRadius(8),
            Background = brand,
            Child = new TextBlock
            {
                Text = src.Manifest.Name[..1].ToUpperInvariant(),
                FontWeight = FontWeights.SemiBold,
                Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(255, 255, 255, 255)),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            },
        });

        var info = new StackPanel { VerticalAlignment = VerticalAlignment.Center, Spacing = 2 };
        info.Children.Add(new TextBlock
        {
            Text = src.Manifest.Name,
            FontFamily = ParkTheme.SansFont,
            FontSize = 14,
            FontWeight = FontWeights.SemiBold,
            Foreground = c.OnSurface,
            MaxLines = 1,
            TextTrimming = TextTrimming.CharacterEllipsis,
        });
        var sub = src.LastLatencyMs is { } ms and < 9000 ? $"{ms} ms · v{src.Manifest.Version}" : $"v{src.Manifest.Version}";
        info.Children.Add(new TextBlock
        {
            Text = sub,
            FontFamily = ParkTheme.MonoFont,
            FontSize = 11,
            Foreground = c.OnSurfaceVariant,
        });
        Grid.SetColumn(info, 1);
        row.Children.Add(info);

        var arrow = new FontIcon
        {
            Glyph = "\uE76C",
            FontSize = 12,
            Foreground = c.OnSurfaceVariant,
            VerticalAlignment = VerticalAlignment.Center,
        };
        Grid.SetColumn(arrow, 2);
        row.Children.Add(arrow);

        var tile = new Button
        {
            Background = c.Card,
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(12),
            Padding = new Thickness(0),
            Content = row,
        };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(tile, src.Manifest.Name);
        tile.Click += (_, _) => onClick();
        return tile;
    }

    private static async Task PopulateContinueShelfAsync(StackPanel host, WorkNavigationCallbacks callbacks, HistoryDomainScope? scope, Action openHistory, DiscoveryTitles titles, int? restoreFocus = null)
    {
        var history = await AppHost.Instance.Library.GetHistoryAsync(limit: 12, scope: scope);
        host.DispatcherQueue.TryEnqueue(() =>
        {
            host.Children.Clear();
            if (history.Count == 0) return;
            var header = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 12 };
            header.Children.Add(new TextBlock
            {
                Text = L.Tr("历史"),
                FontFamily = ParkTheme.SerifFont,
                FontSize = 19,
                FontWeight = FontWeights.SemiBold,
                Foreground = ParkTheme.Current.OnSurface,
            });
            header.Children.Add(ParkKit.TonalButton(L.Tr("查看全部"), onClick: openHistory));
            host.Children.Add(header);

            var hScroll = new ScrollViewer
            {
                HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
                VerticalScrollBarVisibility = ScrollBarVisibility.Disabled,
            };
            var row = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
            foreach (var entry in history)
            {
                var card = WorkCardBuilder.CreateCard(entry.Item, callbacks, width: 152, bindTitle: titles.Bind);
                var index = row.Children.Count;
                var menu = (MenuFlyout)card.ContextFlyout;
                var remove = new MenuFlyoutItem { Text = L.Tr("移除"), Icon = new FontIcon { Glyph = "\uE74D" } };
                remove.Click += async (_, _) =>
                {
                    if (!remove.IsEnabled || card.XamlRoot is not { } root) return;
                    remove.IsEnabled = false;
                    try
                    {
                        var confirm = new ContentDialog
                        {
                            XamlRoot = root, Title = L.Tr("删除选中的历史记录？"), Content = entry.Item.Title,
                            PrimaryButtonText = L.Tr("删除"), CloseButtonText = L.Tr("取消"),
                            DefaultButton = ContentDialogButton.Close,
                        };
                        if (await confirm.ShowAsync() != ContentDialogResult.Primary) return;
                        await AppHost.Instance.Library.RemoveHistoryAsync([entry]);
                        await PopulateContinueShelfAsync(host, callbacks, scope, openHistory, titles, index);
                    }
                    catch
                    {
                        if (card.IsLoaded)
                            await new ContentDialog { XamlRoot = root, Content = L.Tr("保存失败，请重试"), CloseButtonText = L.Tr("确定") }.ShowAsync();
                    }
                    finally { remove.IsEnabled = true; }
                };
                menu.Items.Add(new MenuFlyoutSeparator());
                menu.Items.Add(remove);
                if (restoreFocus is int target && index == Math.Min(target, history.Count - 1))
                {
                    void RestoreOnce(object sender, RoutedEventArgs args)
                    {
                        card.Loaded -= RestoreOnce;
                        card.Focus(FocusState.Keyboard);
                    }
                    card.Loaded += RestoreOnce;
                }
                row.Children.Add(card);
            }
            hScroll.Content = row;
            host.Children.Add(hScroll);
        });
    }

    private static List<string> FilterDomains(IReadOnlyList<string> domains, string dimension, string media)
    {
        return domains.Where(d =>
        {
            var dimOk = dimension switch
            {
                "twoD" => PublicContract.TwoDDomains.Contains(d) || d is "onlineGame" or "other",
                "threeD" => PublicContract.ThreeDDomains.Contains(d) || d is "onlineGame" or "other",
                _ => true,
            };
            if (!dimOk) return false;

            return media switch
            {
                "image" => PublicContract.ImageMediaDomains.Contains(d),
                "video" => PublicContract.VideoMediaDomains.Contains(d),
                "other" => !PublicContract.ImageMediaDomains.Contains(d) && !PublicContract.VideoMediaDomains.Contains(d),
                _ => true,
            };
        }).ToList();
    }
}
