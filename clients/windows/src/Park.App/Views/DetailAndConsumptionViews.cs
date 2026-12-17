using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Microsoft.UI.Xaml.Media.Imaging;
using Park.App.Controls;
using Park.App.Interop;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Library;
using NoteEntry = Park.Native.Bindings.NovelNote;
using Windows.Media.Core;
using Windows.Media.SpeechSynthesis;
using Windows.Storage.Streams;
using Windows.System;

namespace Park.App.Views;

internal sealed class ReaderSurface : Grid
{
    internal Action? RefreshLabels { get; set; }
    internal Microsoft.Win32.SafeHandles.SafeFileHandle? DisplayRequest { get; set; }
}

public static class WorkDetailAndReadersViews
{
    public static FrameworkElement CreateWorkDetailView(
        WorkItem initialWork,
        MainWindow hostWindow,
        WorkNavigationCallbacks callbacks,
        WorkDetail? openedDetail = null)
    {
        var record = AppHost.Instance.Sources.GetSource(initialWork.Source);
        if (record is not null && (record.Manifest.Capabilities.MetadataOnly ||
            record.Manifest.Capabilities is { RankingOnly: true, MetadataDetail: true }))
            return WorkInformation.Create(initialWork, record.Manifest, hostWindow);
        var c = ParkTheme.Current;
        var stageHost = new Grid { Padding = new Thickness(24, 18, 24, 32) };
        stageHost.Children.Add(new ProgressRing { IsActive = true, Width = 38, Height = 38 });

        var revealBlockedTemporarily = false;

        async Task LoadDetailAsync(SiteVerification? resume = null)
        {
            // 验证后重读仍属于当前详情页，关闭标签时撤销未完成的请求。
            using var request = new CancellationTokenSource();
            void Leave(object sender, RoutedEventArgs e) => request.Cancel();
            if (resume != null) stageHost.Unloaded += Leave;
            try
            {
                var srcRec = AppHost.Instance.Sources.GetSource(initialWork.Source);
                var detail = openedDetail ?? await AppHost.Instance.Sources.FetchDetailAsync(initialWork.Source, initialWork.Id, initialWork, request.Token,
                    review: (page, replay, token) => SiteReview.ShowAsync(stageHost, hostWindow, page, replay, token),
                    resume: resume, manualVerification: true);
                request.Token.ThrowIfCancellationRequested();
                var isFav = await AppHost.Instance.Library.IsFavoriteAsync(detail.Item.Source, detail.Item.Id);
                var chProgress = await AppHost.Instance.Library.GetChapterProgressAsync(detail.Item.Source, detail.Item.Id);
                var recentHist = await AppHost.Instance.Library.GetWorkHistoryAsync(detail.Item);
                var tagLabels = await DetailTagMenu.ReadLabelsAsync(detail);

                stageHost.DispatcherQueue.TryEnqueue(() =>
                {
                    stageHost.Children.Clear();
                    if (!revealBlockedTemporarily && AppHost.Instance.CurrentBlockEngine.IsBlocked(detail))
                    {
                        var revealBtn = ParkKit.TonalButton(L.Tr("临时显示本页已屏蔽内容"), "\uE7B3", onClick: () =>
                        {
                            revealBlockedTemporarily = true;
                            _ = LoadDetailAsync();
                        });
                        stageHost.Children.Add(ParkKit.EmptyState("\uE7BA", L.Tr("已隐藏屏蔽内容"), detail.Item.Source, revealBtn));
                        return;
                    }

                    var scroll = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
                    var outer = new StackPanel { Spacing = 24, MaxWidth = 1220 };

                    const double coverWidth = 260;
                    const double columnSpacing = 28;
                    var heroGrid = new Grid { ColumnSpacing = columnSpacing };
                    heroGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                    heroGrid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                    heroGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(coverWidth) });
                    heroGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                    var coverBox = new Grid
                    {
                        Width = coverWidth,
                        MinHeight = 340,
                        MaxHeight = 420,
                        CornerRadius = new CornerRadius(12),
                        Background = c.Card,
                        BorderBrush = c.OutlineVariant,
                        BorderThickness = new Thickness(1),
                    };
                    var phIcon = new FontIcon
                    {
                        Glyph = ParkKit.MediaSemanticGlyph(detail.Item.MediaKind),
                        FontSize = 40,
                        Foreground = c.OnSurfaceVariant,
                    };
                    var coverImg = new Image { Stretch = Stretch.Uniform };
                    coverBox.Children.Add(phIcon);
                    coverBox.Children.Add(coverImg);
                    if (!string.IsNullOrEmpty(detail.Item.Cover))
                        WorkCardBuilder.BindCover(srcRec?.Manifest,detail.Item.Cover,coverImg,phIcon,detail.Item.CoverBlurred);
                    heroGrid.Children.Add(coverBox);

                    var rightCol = new StackPanel { Spacing = 14 };
                    // Full natural-wrapping serif title per DESIGN.md
                    rightCol.Children.Add(ParkKit.SerifHeader(detail.Item.Title, 26));

                    if (!string.IsNullOrEmpty(detail.Item.Subtitle))
                    {
                        rightCol.Children.Add(new TextBlock
                        {
                            Text = detail.Item.Subtitle,
                            FontFamily = ParkTheme.SansFont,
                            FontSize = 14,
                            Foreground = c.OnSurfaceVariant,
                            TextWrapping = TextWrapping.Wrap,
                        });
                    }

                    // Primary + Secondary Action Bar
                    var actionRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
                    if (srcRec?.Manifest is { Category:"game",Capabilities.GameResources:true })
                        actionRow.Children.Add(ParkKit.TonalButton(L.Tr("查看游戏资源"), onClick:() =>
                            hostWindow.NavigatePrimary(() => new GameResourceView(detail.Item,hostWindow))));

                    var primaryLabel = detail.Item.MediaKind switch
                    {
                        "video" or "voice" => L.Tr("播放"),
                        "novel" => L.Tr("阅读"),
                        "article" => L.Tr("阅读"),
                        _ => L.Tr("阅读"),
                    };

                    if (detail.EffectiveChapters.Count > 0)
                    {
                        var target = PlaybackResolver.Resolve(detail, recentHist, chProgress);
                        var label = recentHist?.ChapterId == target.ChapterId && detail.Item.MediaKind is "comic" or "novel"
                            ? L.Tr("继续阅读") : primaryLabel;
                        actionRow.Children.Add(ParkKit.PrimaryButton(label, "\uE768", () =>
                            OpenConsumptionView(detail, target.ChapterId, target.ChapterTitle, target.Page, target.PositionSeconds, hostWindow)));
                    }

                    var favBtn = ParkKit.TonalButton(L.Tr("收藏"), isFav ? "\uE735" : "\uE734", selected: isFav);
                    var favoriteStatus = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
                    int favoriteRevision = 0;
                    async Task ReadFavoriteAsync()
                    {
                        int revision = ++favoriteRevision;
                        try
                        {
                            bool current = await AppHost.Instance.Library.IsFavoriteAsync(detail.Item.Source, detail.Item.Id);
                            if (!favBtn.IsLoaded || favoriteRevision != revision) return;
                            ParkKit.SetTonalButtonSelection(favBtn, current, current ? "\uE735" : "\uE734");
                        }
                        catch (Exception) { if (favBtn.IsLoaded) FavoriteError(); }
                    }
                    void FavoriteError()
                    {
                        favoriteStatus.Text = L.Tr("操作失败，请重试");
                        favoriteStatus.Visibility = Visibility.Visible;
                    }
                    void WorkChanged(string uid)
                    {
                        if (uid == detail.Item.Uid) favBtn.DispatcherQueue.TryEnqueue(() => _ = ReadFavoriteAsync());
                    }
                    favBtn.Loaded += (_, _) => { AppHost.Instance.Library.WorkChanged += WorkChanged; _ = ReadFavoriteAsync(); };
                    favBtn.Unloaded += (_, _) => { favoriteRevision++; AppHost.Instance.Library.WorkChanged -= WorkChanged; };
                    favBtn.Click += async (_, _) =>
                    {
                        if (!favBtn.IsEnabled) return;
                        favBtn.IsEnabled = false;
                        favoriteStatus.Visibility = Visibility.Collapsed;
                        try { await FavoriteCommand.ToggleAsync(favBtn, detail.Item, callbacks); }
                        catch (Exception) { if (favBtn.IsLoaded) FavoriteError(); }
                        finally { favBtn.IsEnabled = true; }
                    };
                    actionRow.Children.Add(favBtn);
                    if (detail.Chapters is { Count: > 0 } && detail.CanSubscribeWork)
                    {
                        var subscribe=ParkKit.TonalButton(L.Tr("订阅作品更新"));
                        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(subscribe,L.Tr("订阅作品更新"));
                        CancellationTokenSource? saving=null;
                        subscribe.Unloaded+=(_,_)=>saving?.Cancel();
                        subscribe.Click+=async (_,_) => {
                            if(saving is not null)return;
                            using var request=new CancellationTokenSource();saving=request;subscribe.IsEnabled=false;
                            try {
                                var app=AppHost.Instance;
                                var result=await DetailSubscriptions.SaveAsync(app.Database,detail.Item.Source,"work",detail.Item.Id,
                                    detail.Item.Title,app.Sources.NormalizeSubscriptionAsync,request.Token);
                                if(!request.IsCancellationRequested){
                                    favoriteStatus.Text=result.Added?L.Tr("已添加更新订阅"):L.Tr("该订阅目标已存在");
                                    favoriteStatus.Visibility=Visibility.Visible;
                                }
                            }
                            catch(OperationCanceledException) when(request.IsCancellationRequested){ }
                            catch(Exception){if(subscribe.IsLoaded)FavoriteError();}
                            finally{saving=null;subscribe.IsEnabled=true;}
                        };
                        actionRow.Children.Add(subscribe);
                    }

                    bool descending = false;
                    var capabilities = srcRec?.Manifest.Capabilities;
                    if ((capabilities?.Chapter == true || capabilities?.TextChapter == true) && detail.EffectiveChapters.Count > 0)
                    {
                        actionRow.Children.Add(ParkKit.TonalButton(L.Tr("下载"), "\uE896", onClick: async () =>
                            await ChapterDirectory.ChooseAsync(hostWindow, detail, true, descending, () => Task.CompletedTask)));
                    }

                    if (!string.IsNullOrEmpty(detail.Url) && Uri.TryCreate(detail.Url, UriKind.Absolute, out var origUri))
                    {
                        actionRow.Children.Add(ParkKit.TonalButton("URL", "\uE8A7", onClick: () => _ = Launcher.LaunchUriAsync(origUri)));
                    }

                    rightCol.Children.Add(actionRow);
                    rightCol.Children.Add(favoriteStatus);

                    // Description
                    if (!string.IsNullOrWhiteSpace(detail.Description))
                    {
                        rightCol.Children.Add(new TextBlock
                        {
                            Text = detail.Description,
                            FontFamily = ParkTheme.SansFont,
                            FontSize = 13.5,
                            Foreground = c.OnSurface,
                            TextWrapping = TextWrapping.Wrap,
                            IsTextSelectionEnabled = true,
                        });
                    }

                    if (detail.Item.Authors.Count > 0 && !detail.TagGroups.SelectMany(group => group.Tags)
                        .Any(tag => detail.Item.Authors.Contains(tag.Name)))
                    {
                        var authorSearch = detail.Item.RawJson["authorSearch"] as System.Text.Json.Nodes.JsonObject;
                        foreach (var author in detail.Item.Authors)
                        {
                            var authorButton = ParkKit.TonalButton(author);
                            var status = new TextBlock { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
                            DetailTagMenu.Attach(authorButton,status,detail.Item.Source,new TagEntry(author,
                                authorSearch?["keyword"]?.ToString() ?? author, Filters:authorSearch?["filters"] as System.Text.Json.Nodes.JsonObject),
                                "",null,detail.CanSubscribe);
                            if (authorSearch?["url"]?.ToString() is { Length: > 0 } address)
                                rightCol.Children.Add(ContentLink(address, author, authorButton, status));
                            else
                            {
                                authorButton.Click += (_, _) => callbacks.SearchTagInSource?.Invoke(detail.Item.Source,
                                    authorSearch?["keyword"]?.ToString() ?? author, authorSearch?["filters"] as System.Text.Json.Nodes.JsonObject);
                                rightCol.Children.Add(authorButton);
                                rightCol.Children.Add(status);
                            }
                        }
                    }

                    var tagUpdates = new List<Action<Dictionary<(string,string),string>>>();
                    if(DetailTagSearch.Create(detail,(source,keyword,filters)=>hostWindow.OpenSource(source,keyword,filters,returnView:stageHost),tagLabels) is { } multiTag)rightCol.Children.Add(multiTag);
                    // Namespaced ActionTags
                    foreach (var group in detail.TagGroups)
                    {
                        var tagRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
                        tagRow.Children.Add(new TextBlock
                        {
                            Text = $"{L.TranslatePlugin(srcRec?.Manifest.I18n, group.Label)}:",
                            FontSize = 12.5,
                            FontWeight = FontWeights.SemiBold,
                            Foreground = c.OnSurfaceVariant,
                            VerticalAlignment = VerticalAlignment.Center,
                        });

                        var wrap = new GridView { SelectionMode = ListViewSelectionMode.None, IsItemClickEnabled = false };
                        var tagStatus = new TextBlock { Visibility=Visibility.Collapsed, TextWrapping=TextWrapping.Wrap };
                        foreach (var tag in group.Tags)
                        {
                            var label = tagLabels.GetValueOrDefault((group.Namespace,tag.Name));
                            var chip = ParkKit.TonalButton(label ?? tag.Name, onClick: () => callbacks.SearchTagInSource?.Invoke(detail.Item.Source, tag.Keyword, tag.Filters));
                            DetailTagMenu.Attach(chip,tagStatus,detail.Item.Source,tag,group.Namespace,label,detail.CanSubscribe);
                            tagUpdates.Add(labels =>
                            {
                                var translated = labels.GetValueOrDefault((group.Namespace,tag.Name));
                                ParkKit.SetTonalButtonLabel(chip, translated ?? tag.Name);
                                DetailTagMenu.Attach(chip,tagStatus,detail.Item.Source,tag,group.Namespace,translated,detail.CanSubscribe);
                            });
                            chip.MinHeight = 28;
                            chip.Padding = new Thickness(10, 3, 10, 3);
                            wrap.Items.Add(chip);
                        }
                        rightCol.Children.Add(tagRow);
                        rightCol.Children.Add(wrap);
                        rightCol.Children.Add(tagStatus);
                    }

                    if (tagUpdates.Count > 0 && DictionarySettings.Offered(detail.Item.Source,L.CurrentLocale))
                    {
                        var locale = L.CurrentLocale;
                        void OpenDictionary() => hostWindow.NavigatePrimary(() =>
                        {
                            var panel = new StackPanel { Spacing = 12, Padding = new Thickness(24) };
                            panel.Children.Add(new TextBlock { Text = L.Tr("翻译包管理"), FontSize = 22, FontWeight = FontWeights.SemiBold });
                            panel.Children.Add(new DictionarySettings(detail.Item.Source,locale));
                            return new ScrollViewer { Content = panel };
                        }, true, stageHost);
                        var guide = new DictionaryReminder(detail.Item.Source,locale,OpenDictionary,async () =>
                        {
                            var labels = await DetailTagMenu.ReadLabelsAsync(detail);
                            foreach (var refresh in tagUpdates) refresh(labels);
                        });
                        rightCol.Children.Add(guide);
                    }
                    Grid.SetColumn(rightCol, 1);
                    heroGrid.Children.Add(rightCol);
                    var textSettings = new Windows.UI.ViewManagement.UISettings();
                    void ArrangeHeader()
                    {
                        double width = heroGrid.ActualWidth;
                        if (width <= 0) return;
                        double actionWidth = (actionRow.Children.Count - 1) * actionRow.Spacing;
                        foreach (var button in actionRow.Children)
                        {
                            button.Measure(new Windows.Foundation.Size(double.PositiveInfinity, double.PositiveInfinity));
                            actionWidth += button.DesiredSize.Width;
                        }
                        double sideWidth = width - coverWidth - columnSpacing;
                        bool sideBySide = width >= 960 && sideWidth >= Math.Max(actionWidth, 440 * textSettings.TextScaleFactor);
                        heroGrid.ColumnSpacing = sideBySide ? columnSpacing : 0;
                        heroGrid.RowSpacing = sideBySide ? 0 : 18;
                        heroGrid.ColumnDefinitions[0].Width = sideBySide ? new GridLength(coverWidth) : new GridLength(1, GridUnitType.Star);
                        heroGrid.ColumnDefinitions[1].Width = sideBySide ? new GridLength(1, GridUnitType.Star) : new GridLength(0);
                        coverBox.Width = Math.Min(coverWidth, width);
                        Grid.SetColumn(rightCol, sideBySide ? 1 : 0);
                        Grid.SetRow(rightCol, sideBySide ? 0 : 1);
                        actionRow.Orientation = actionWidth <= (sideBySide ? sideWidth : width)
                            ? Orientation.Horizontal : Orientation.Vertical;
                    }
                    heroGrid.SizeChanged += (_, _) => ArrangeHeader();
                    outer.Children.Add(heroGrid);

                    // Article Sequential Blocks (for type: 'article' feed posts)
                    if (detail.Blocks.Count > 0)
                    {
                        var articleStack = new StackPanel { Spacing = 14, MaxWidth = 820 };
                        foreach (var blk in detail.Blocks)
                        {
                            if (blk.Type == "text" && !string.IsNullOrWhiteSpace(blk.Text))
                            {
                                articleStack.Children.Add(new TextBlock
                                {
                                    Text = blk.Text,
                                    FontFamily = ParkTheme.SansFont,
                                    FontSize = 15,
                                    LineHeight = 26,
                                    Foreground = c.OnSurface,
                                    TextWrapping = TextWrapping.Wrap,
                                    IsTextSelectionEnabled = true,
                                });
                            }
                            else if (blk.Type == "image" && !string.IsNullOrEmpty(blk.Url))
                            {
                                var blkImg = new Image { MaxHeight = 680, Stretch = Stretch.Uniform };
                                _ = WorkCardBuilder.LoadCoverIntoImageAsync(srcRec?.Manifest, blk.Url, blkImg);
                                articleStack.Children.Add(blkImg);
                            }
                        }
                        outer.Children.Add(articleStack);
                    }

                    // Chapters / Episodes List
                    if (detail.EffectiveChapters.Count > 0 && detail.Blocks.Count == 0)
                    {
                        var directory = new StackPanel { Spacing = 8 };
                        var controls = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                        var entries = new ContentControl { HorizontalContentAlignment = HorizontalAlignment.Stretch };
                        var sort = new Button();
                        void RenderDirectory()
                        {
                            sort.Content = L.Tr(descending ? "倒序" : "正序");
                            var ordered = descending ? detail.EffectiveChapters.Reverse() : detail.EffectiveChapters;
                            var chRows = ordered.Select(ch =>
                            {
                                chProgress.TryGetValue(ch.Id, out var snap);
                                var rowGrid = new Grid();
                                rowGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                                rowGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                                var titleLbl = new TextBlock
                                {
                                    Text = snap?.Read == true ? $"✓ {ch.Title}" : ch.Title,
                                    FontFamily = ParkTheme.SansFont,
                                    Foreground = snap?.Read == true ? c.OnSurfaceVariant : c.OnSurface,
                                    VerticalAlignment = VerticalAlignment.Center,
                                };
                                rowGrid.Children.Add(titleLbl);

                                var capturedCh = ch;
                                var openChBtn = ParkKit.TonalButton(primaryLabel, "\uE768", onClick: () =>
                                {
                                    OpenConsumptionView(detail, capturedCh.Id, capturedCh.Title, snap?.LastPage ?? 0, snap?.Position ?? 0, hostWindow);
                                });
                                Grid.SetColumn(openChBtn, 1);
                                rowGrid.Children.Add(openChBtn);
                                return (UIElement)rowGrid;
                            });
                            entries.Content = ParkKit.RowGroupCard($"{detail.EffectiveChapters.Count}", chRows);
                        }
                        sort.Click += (_, _) => { descending = !descending; RenderDirectory(); };
                        controls.Children.Add(sort);
                        if (detail.Item.MediaKind != "video")
                        {
                            controls.Children.Add(ParkKit.TonalButton(L.Tr("管理章节"), onClick: async () =>
                                await ChapterDirectory.ChooseAsync(hostWindow, detail, false, descending, async () =>
                                {
                                    chProgress = await AppHost.Instance.Library.GetChapterProgressAsync(detail.Item.Source, detail.Item.Id);
                                    RenderDirectory();
                                })));
                        }
                        RenderDirectory();
                        directory.Children.Add(controls);
                        directory.Children.Add(entries);
                        outer.Children.Add(directory);
                    }

                    if (detail.Variants.Count > 0 || !string.IsNullOrWhiteSpace(detail.Item.WorkCode))
                    {
                        var editions = new List<UIElement>();
                        foreach (var variant in detail.Variants)
                        {
                            var labels = (variant.RawJson["editions"] as System.Text.Json.Nodes.JsonArray)?
                                .Select(entry => L.TranslatePlugin(srcRec?.Manifest.I18n, entry?.ToString() ?? string.Empty))
                                .Where(label => !string.IsNullOrWhiteSpace(label));
                            var label = string.Join(" · ", labels ?? []);
                            editions.Add(ParkKit.TonalButton(label.Length == 0 ? variant.Title : label,
                                onClick: () => callbacks.OpenWork(variant, false)));
                        }
                        if (detail.Item.WorkCode?.Trim() is { Length: > 0 } code && srcRec is not null)
                        {
                            if (srcRec.Manifest.Capabilities.Search)
                                editions.Add(ParkKit.TonalButton(L.Tr("站内查找版本"),
                                    onClick: () => callbacks.SearchTagInSource?.Invoke(detail.Item.Source, code, null)));
                            editions.Add(ParkKit.TonalButton(L.Tr("跨站查找版本"),
                                onClick: () => hostWindow.SearchAcrossSources(code, srcRec.Manifest.Category)));
                        }
                        if (editions.Count > 0) outer.Children.Add(ParkKit.RowGroupCard(L.Tr("其他版本"), editions));
                    }

                    if (detail.Item.MediaKind == "comic" && detail.EffectiveChapters.Count > 0 &&
                        (detail.Thumbnails.Count > 0 || detail.HasThumbnailPages && detail.ThumbnailTotal != 0))
                    {
                        var target = PlaybackResolver.Resolve(detail, recentHist, chProgress);
                        outer.Children.Add(DetailThumbnails.Create(detail, srcRec?.Manifest, page =>
                            OpenConsumptionView(detail, target.ChapterId, target.ChapterTitle, page, 0, hostWindow), ReviewSection));
                    }

                    // Related Works Shelf
                    if (detail.Related.Count > 0)
                    {
                        var relScroll = new ScrollViewer
                        {
                            HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
                            VerticalScrollBarVisibility = ScrollBarVisibility.Disabled,
                        };
                        var relRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
                        foreach (var r in detail.Related.Where(w => !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)))
                            relRow.Children.Add(WorkCardBuilder.CreateCard(r, callbacks, width: 162));
                        relScroll.Content = relRow;
                        outer.Children.Add(relScroll);
                    }

                    FrameworkElement ContentLink(string address, string label, Button? control = null, TextBlock? feedback = null)
                    {
                        var button = control ?? ParkKit.TonalButton(label);
                        var status = feedback ?? new TextBlock { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
                        var panel = new StackPanel { Spacing = 4 };
                        panel.Children.Add(button);
                        panel.Children.Add(status);
                        CancellationTokenSource? pending = null;
                        button.Unloaded += (_, _) => pending?.Cancel();
                        button.Click += async (_, _) =>
                        {
                            using var request = new CancellationTokenSource();
                            pending = request;
                            button.IsEnabled = false;
                            status.Visibility = Visibility.Collapsed;
                            try
                            {
                                var target = await AppHost.Instance.Sources.ResolveContentLinkAsync(detail.Item.Source, address, request.Token, ReviewSection);
                                request.Token.ThrowIfCancellationRequested();
                                if (target.Kind == "search") hostWindow.OpenSource(target.Source, link: target.Target, returnView: stageHost);
                                else if (target.Kind == "author-playlist" && control is not null)
                                    hostWindow.NavigatePrimary(() => AuthorPlaylistViews.Author(hostWindow,target.Source,target.Target,label),true,stageHost);
                                else if (target.Kind == "author-playlist") hostWindow.OpenSource(target.Source,link:target.Target,returnView:stageHost);
                                else if (target.Kind == "work")
                                    hostWindow.OpenWork(WorkItem.FromJson(target.Source, new System.Text.Json.Nodes.JsonObject { ["id"] = target.Target, ["title"] = label }), returnView: stageHost);
                                else if (!await Launcher.LaunchUriAsync(new Uri(target.Target))) throw new InvalidOperationException();
                            }
                            catch (OperationCanceledException) when (request.IsCancellationRequested) { }
                            catch (Exception) { status.Text = L.Tr("无法打开原站"); status.Visibility = Visibility.Visible; }
                            finally { pending = null; button.IsEnabled = true; }
                        };
                        return panel;
                    }

                    Task<bool> ReviewSection(Uri page, bool replay, CancellationToken token) =>
                        SiteReview.ShowAsync(stageHost, hostWindow, page, replay, token);
                    if (detail.HasComments) outer.Children.Add(WorkDetailSection.Create(detail, srcRec?.Manifest, true, callbacks, ReviewSection, (address, label) => ContentLink(address, label)));
                    if (detail.HasRelated) outer.Children.Add(WorkDetailSection.Create(detail, srcRec?.Manifest, false, callbacks, ReviewSection, (address, label) => ContentLink(address, label)));
                    scroll.Content = outer;
                    stageHost.Children.Add(scroll);
                });
            }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (Exception error)
            {
                stageHost.DispatcherQueue.TryEnqueue(() =>
                {
                    stageHost.Children.Clear();
                    var verify = VerificationView.Action(error, LoadDetailAsync);
                    var retry = verify ?? ParkKit.PrimaryButton(L.Tr("重试"), "\uE72C", () => _ = LoadDetailAsync());
                    var message = verify == null ? L.Tr("加载失败") : L.Tr("站点验证暂未完成");
                    stageHost.Children.Add(ParkKit.EmptyState("\uE783", message, $"{initialWork.Title} · {initialWork.Source}", retry));
                });
            }
            finally { stageHost.Unloaded -= Leave; }
        }

        _ = LoadDetailAsync();
        return stageHost;
    }

    internal static void OpenConsumptionView(
        WorkDetail detail,
        string chapterId,
        string chapterTitle,
        int startPage,
        int startPositionSec,
        MainWindow hostWindow)
    {
        if (detail.Item.MediaKind == "novel")
        {
            hostWindow.NavigatePrimary(() => CreateNovelReaderView(detail, chapterId, chapterTitle, hostWindow));
        }
        else if (detail.Item.MediaKind is "video" or "voice")
        {
            hostWindow.NavigatePrimary(() => CreateMediaPlayerView(detail, chapterId, chapterTitle, startPositionSec, hostWindow));
        }
        else
        {
            var local = AppHost.Instance.Downloads.Snapshot().FirstOrDefault(task =>
                task.Status == DownloadStatus.Completed && task.Work.Source == detail.Item.Source &&
                task.Work.Id == detail.Item.Id && task.ChapterId == chapterId);
            hostWindow.NavigatePrimary(() => CreateComicReaderView(detail.Item, chapterId, chapterTitle, startPage, hostWindow, local, detail.EffectiveChapters));
        }
    }

    public static FrameworkElement CreateComicReaderView(
        WorkItem item,
        string chapterId,
        string chapterTitle,
        int initialPage,
        MainWindow hostWindow, DownloadTaskItem? offline=null, IReadOnlyList<ChapterInfo>? directory=null)
    {
        var c = ParkTheme.Current;
        var srcManifest = AppHost.Instance.Sources.GetSource(item.Source)?.Manifest;
        var root = new ReaderSurface
        {
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(255, 11, 10, 9)),
            IsTabStop = true,
        };

        var canvasHost = new Grid { Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent), IsDoubleTapEnabled = true };
        root.Children.Add(canvasHost);

        var dimLayer = new Border { IsHitTestVisible = false };
        var warmLayer = new Border { IsHitTestVisible = false };
        root.Children.Add(dimLayer);
        root.Children.Add(warmLayer);

        // Floating Acrylic ReaderChrome (never reflows underlying comic image!)
        var pageBadge = new TextBlock
        {
            Text = "…",
            FontFamily = ParkTheme.MonoFont,
            FontSize = 13,
            Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(255, 236, 233, 227)),
            VerticalAlignment = VerticalAlignment.Center,
        };

        bool UseDualPages() => AppSettings.Instance.ReaderDual switch
        {
            "always" => true,
            "landscape" => root.ActualWidth > root.ActualHeight,
            _ => false,
        };
        var lifetime = new CancellationTokenSource();
        var library = AppHost.Instance.Library;
        ReaderPageMode? workMode = null;
        var effectiveMode = AppSettings.Instance.ReaderMode;
        var verticalMode = effectiveMode == ReaderPageMode.Vertical;
        var modeRevision = 0;
        var modeReady = false;
        ComicStrip? strip = null;
        ScrollViewer? pagedViewport = null;
        int? recorded = null;
        var pages = new List<ChapterPage>();
        string[]? offlineExtensions = null;
        var widePages = new HashSet<int>();
        bool secondHalf = false;
        var currentIndex = Math.Max(0, initialPage);

        var chromeBar = new Border
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Bottom,
            Margin = new Thickness(24, 0, 24, 22),
            Padding = new Thickness(18, 10, 18, 10),
            CornerRadius = new CornerRadius(18),
            Background = c.ContainerHigh,
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(1),
        };

        var chromeStack = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        var prevBtn = ParkKit.TonalButton("←");
        var nextBtn = ParkKit.TonalButton("→");
        var progressButton = new Button { Content = pageBadge, IsEnabled = false };
        var dualBtn = ParkKit.TonalButton(L.Tr("双页并排"), selected: UseDualPages());
        var displayBtn = ParkKit.TonalButton(L.Tr("阅读设置"), "\uE713");
        root.RefreshLabels = () =>
        {
            ToolTipService.SetToolTip(progressButton, L.Tr("阅读进度"));
            ParkKit.SetTonalButtonLabel(dualBtn, L.Tr("双页并排"));
            ParkKit.SetTonalButtonLabel(displayBtn, L.Tr("阅读设置"));
        };
        var fullBtn = ParkKit.TonalButton("F11", "\uE740", onClick: () => NativeWindowHelper.ToggleFullScreen(hostWindow));

        directory ??= ChapterInfo.ReadDirectory(item.RawJson);
        int at = directory?.ToList().FindIndex(ch => ch.Id == chapterId) ?? -1;
        ChapterInfo? previous = at > 0 ? directory![at - 1] : null;
        ChapterInfo? next = at >= 0 && at + 1 < directory!.Count ? directory[at + 1] : null;
        var switchingChapter = false;
        var chapterError = new TextBlock { Visibility = Visibility.Collapsed, TextWrapping = TextWrapping.Wrap };
        async Task OpenChapter(ChapterInfo? target)
        {
            if (target is null || switchingChapter || !root.IsLoaded) return;
            switchingChapter = true;
            try
            {
                var positions = await library.GetChapterProgressAsync(item.Source, item.Id, lifetime.Token);
                if (!root.IsLoaded || lifetime.IsCancellationRequested) return;
                var saved = positions.GetValueOrDefault(target.Id)?.LastPage ?? 0;
                var local = AppHost.Instance.Downloads.Snapshot().FirstOrDefault(task => task.Status == DownloadStatus.Completed &&
                    task.Work.Source == item.Source && task.Work.Id == item.Id && task.ChapterId == target.Id);
                hostWindow.NavigatePrimary(() => CreateComicReaderView(item, target.Id, target.Title, saved, hostWindow, local, directory), recordHistory: false);
            }
            catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
            catch (Exception)
            {
                chapterError.Text = L.Tr("加载失败");
                chapterError.Visibility = Visibility.Visible;
            }
            finally { switchingChapter = false; }
        }
        if (previous is not null || next is not null)
        {
            var chapters = new MenuFlyout();
            foreach (var (label, target) in new[] { ("上一章", previous), ("下一章", next) })
            {
                var entry = new MenuFlyoutItem { Text = L.Tr(label), IsEnabled = target is not null };
                entry.Click += async (_, _) => await OpenChapter(target);
                chapters.Items.Add(entry);
            }
            chromeStack.Children.Add(new DropDownButton { Content = L.Tr("章节"), Flyout = chapters });
        }
        chromeStack.Children.Add(prevBtn);
        ToolTipService.SetToolTip(progressButton, L.Tr("阅读进度"));
        chromeStack.Children.Add(progressButton);
        chromeStack.Children.Add(nextBtn);
        chromeStack.Children.Add(dualBtn);
        chromeStack.Children.Add(displayBtn);
        chromeStack.Children.Add(fullBtn);
        chromeBar.Child = new StackPanel { Children = { chromeStack, chapterError } };
        root.Children.Add(chromeBar);

        var counter = new TextBlock { Foreground = new SolidColorBrush(Microsoft.UI.Colors.White) };
        var counterFrame = new Border
        {
            Child = counter, IsHitTestVisible = false, Margin = new Thickness(12),
            HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Bottom,
            Padding = new Thickness(8, 3, 8, 3), CornerRadius = new CornerRadius(8),
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(185, 0, 0, 0)),
        };
        root.Children.Add(counterFrame);
        var prefs = AppSettings.Instance;
        var rotation = new ReaderRotation();
        void SyncDisplayRequest()
        {
            if (!rotation.Update(root.IsLoaded && hostWindow.IsActiveWindow, prefs.ReaderOrientation))
            {
                chapterError.Text = L.Tr("当前窗口的方向由系统管理");
                chapterError.Visibility = chromeBar.Visibility = Visibility.Visible;
            }
            if (root.IsLoaded && hostWindow.IsActiveWindow && prefs.KeepScreenOn)
            {
                root.DisplayRequest ??= ReadingDisplayRequest.Acquire(L.Tr("阅读时保持屏幕常亮"));
                return;
            }
            root.DisplayRequest?.Dispose();
            root.DisplayRequest = null;
        }
        void WindowActivity(object sender, WindowActivatedEventArgs args) => SyncDisplayRequest();
        void ApplyAppearance()
        {
            var background = prefs.ReaderBackground switch { "white" => (byte)255, "gray" => (byte)48, _ => (byte)0 };
            root.Background = new SolidColorBrush(Windows.UI.Color.FromArgb(255, background, background, background));
            dimLayer.Background = new SolidColorBrush(Windows.UI.Color.FromArgb((byte)Math.Round(prefs.ReaderDim * 255), 0, 0, 0));
            warmLayer.Background = new SolidColorBrush(Windows.UI.Color.FromArgb((byte)Math.Round(prefs.ReaderWarm * 255), 255, 152, 0));
            counterFrame.Visibility = prefs.ReaderShowPageNumber && chromeBar.Visibility == Visibility.Collapsed
                ? Visibility.Visible : Visibility.Collapsed;
        }
        void ApplyMode()
        {
            var mode = workMode ?? prefs.ReaderMode;
            if (mode == effectiveMode) return;
            effectiveMode = mode;
            secondHalf = false;
            verticalMode = mode == ReaderPageMode.Vertical;
            strip = null;
            RenderCurrentSpread();
        }
        async Task RefreshMode()
        {
            var revision = ++modeRevision;
            var mode = await library.ReadWorkReaderModeAsync(item);
            if (revision != modeRevision) return;
            workMode = mode;
            modeReady = true;
            ApplyMode();
        }
        void WorkModeChanged(string uid)
        {
            if (uid == item.Uid) root.DispatcherQueue.TryEnqueue(async () =>
            {
                try { await RefreshMode(); }
                catch (Exception) { modeReady = false; }
            });
        }
        void DisplaySettingChanged(SettingsDomain domain, string key)
        {
            if (domain == SettingsDomain.Reader && key is "keepScreenOn" or "readerOrientation") root.DispatcherQueue.TryEnqueue(SyncDisplayRequest);
            if (domain == SettingsDomain.Reader && key is "readerDual" or "readerCoverSingle")
                root.DispatcherQueue.TryEnqueue(() => { secondHalf = false; if (!verticalMode) RenderCurrentSpread(); });
            if (domain == SettingsDomain.Reader && key == "readerSplitWide")
                root.DispatcherQueue.TryEnqueue(() => { secondHalf = false; RenderCurrentSpread(); });
            if (domain == SettingsDomain.Reader && key is "readerGrayscale" or "readerInvert" or "readerGap" or "readerCrop")
                root.DispatcherQueue.TryEnqueue(() => { strip = null; RenderCurrentSpread(); });
            if (domain == SettingsDomain.Reader && key == "readerMode")
                root.DispatcherQueue.TryEnqueue(ApplyMode);
            if (domain == SettingsDomain.Reader && key is "readerBackground" or "readerDim" or "readerWarm" or "readerShowPageNumber")
                root.DispatcherQueue.TryEnqueue(ApplyAppearance);
        }
        root.Loaded += (_, _) =>
        {
            prefs.Changed += DisplaySettingChanged;
            library.ReaderModeChanged += WorkModeChanged;
            hostWindow.Activated += WindowActivity;
            SyncDisplayRequest();
            ApplyAppearance();
        };
        root.Unloaded += (_, _) =>
        {
            prefs.Changed -= DisplaySettingChanged;
            library.ReaderModeChanged -= WorkModeChanged;
            modeRevision++;
        };
        var displayFlyout = new Flyout();
        displayFlyout.Opening += (_, _) =>
        {
            var fields = new StackPanel { Spacing = 10, MinWidth = 220 };
            var modes = new ComboBox { Header = L.Tr("阅读模式（仅本作）"), IsEnabled = modeReady };
            foreach (var label in new[] { "上下滚动（条漫）", "左右翻页（从左到右）", "左右翻页（日漫，从右到左）" })
                modes.Items.Add(L.Tr(label));
            modes.SelectedIndex = (int)(workMode ?? prefs.ReaderMode);
            var promote = new Button { Content = L.Tr("设为默认"), IsEnabled = workMode.HasValue && workMode != prefs.ReaderMode };
            var follow = new Button { Content = L.Tr("跟随默认"), IsEnabled = workMode.HasValue };
            var feedback = new TextBlock { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
            async Task SaveMode(ReaderPageMode? selected)
            {
                modes.IsEnabled = promote.IsEnabled = follow.IsEnabled = false;
                try
                {
                    await library.SetWorkReaderModeAsync(item, selected);
                    await RefreshMode();
                    displayFlyout.Hide();
                }
                catch (Exception)
                {
                    feedback.Text = L.Tr("保存失败，请重试");
                    feedback.Visibility = Visibility.Visible;
                    modes.IsEnabled = true;
                    promote.IsEnabled = workMode.HasValue && workMode != prefs.ReaderMode;
                    follow.IsEnabled = workMode.HasValue;
                }
            }
            modes.SelectionChanged += async (_, _) =>
            {
                if (modes.SelectedIndex >= 0) await SaveMode((ReaderPageMode)modes.SelectedIndex);
            };
            promote.Click += async (_, _) =>
            {
                if (workMode is not { } mode) return;
                try
                {
                    prefs.ReaderMode = mode;
                    await prefs.FlushAsync();
                    displayFlyout.Hide();
                }
                catch (Exception)
                {
                    feedback.Text = L.Tr("保存失败，请重试");
                    feedback.Visibility = Visibility.Visible;
                }
            };
            follow.Click += async (_, _) => await SaveMode(null);
            fields.Children.Add(modes);
            fields.Children.Add(promote);
            fields.Children.Add(follow);
            fields.Children.Add(feedback);
            if (!verticalMode)
            {
                var policies = new[] { "off", "landscape", "always" };
                var spreads = new ComboBox { Header = L.Tr("双页显示") };
                foreach (var label in new[] { "关闭", "横屏时", "总是" }) spreads.Items.Add(L.Tr(label));
                spreads.SelectedIndex = Array.IndexOf(policies, prefs.ReaderDual);
                var cover = new CheckBox { Content = L.Tr("首页单独显示"), IsChecked = prefs.ReaderCoverSingle, IsEnabled = prefs.ReaderDual != "off" };
                spreads.SelectionChanged += (_, _) =>
                {
                    if (spreads.SelectedIndex < 0) return;
                    prefs.ReaderDual = policies[spreads.SelectedIndex];
                    cover.IsEnabled = prefs.ReaderDual != "off";
                };
                cover.Click += (_, _) => prefs.ReaderCoverSingle = cover.IsChecked == true;
                fields.Children.Add(spreads);
                fields.Children.Add(cover);
            }
            var background = new ComboBox { Header = L.Tr("背景颜色") };
            foreach (var label in new[] { "黑", "灰", "白" }) background.Items.Add(L.Tr(label));
            background.SelectedIndex = prefs.ReaderBackground switch { "gray" => 1, "white" => 2, _ => 0 };
            background.SelectionChanged += (_, _) => prefs.ReaderBackground = background.SelectedIndex switch { 1 => "gray", 2 => "white", _ => "black" };
            fields.Children.Add(background);
            void AddSlider(string label, double value, double maximum, Action<double> save, double step = 0.05)
            {
                var slider = new Slider { Header = L.Tr(label), Minimum = 0, Maximum = maximum, StepFrequency = step, Value = value };
                slider.ValueChanged += (_, e) => save(e.NewValue);
                fields.Children.Add(slider);
            }
            CheckBox AddToggle(string label, bool initial, Action<bool> save)
            {
                var toggle = new CheckBox { Content = L.Tr(label), IsChecked = initial };
                toggle.Click += (_, _) => save(toggle.IsChecked == true);
                fields.Children.Add(toggle);
                return toggle;
            }
            AddToggle("翻页动画", prefs.ReaderAnimate, value => prefs.ReaderAnimate = value);
            AddToggle("阅读时保持屏幕常亮", prefs.KeepScreenOn, value => prefs.KeepScreenOn = value);
            if (ReaderRotation.Available)
            {
                var orientation = new ComboBox { Header = L.Tr("屏幕方向"), HorizontalAlignment = HorizontalAlignment.Stretch };
                foreach (var label in new[] { "跟随系统", "竖屏", "横屏" }) orientation.Items.Add(L.Tr(label));
                orientation.SelectedIndex = prefs.ReaderOrientation switch { "portrait" => 1, "landscape" => 2, _ => 0 };
                orientation.SelectionChanged += (_, _) => prefs.ReaderOrientation = orientation.SelectedIndex switch
                    { 1 => "portrait", 2 => "landscape", _ => "auto" };
                fields.Children.Add(orientation);
            }
            AddSlider("页间距", prefs.ReaderGap, 32, value => prefs.ReaderGap = value, 1);
            AddToggle("裁剪白边", prefs.ReaderCrop, value => prefs.ReaderCrop = value);
            AddToggle("拆分宽页", prefs.ReaderSplitWide, value => prefs.ReaderSplitWide = value);
            var tap = AddToggle("点击翻页", prefs.TapToPage, value => prefs.TapToPage = value);
            var zones = new ComboBox { Header = L.Tr("点击区域"), IsEnabled = prefs.TapToPage };
            foreach (var label in new[] { "自动（随阅读模式）", "左右分区", "L 形", "Kindle 式", "边缘", "已关闭" })
                zones.Items.Add(L.Tr(label));
            zones.SelectedIndex = prefs.ReaderTapLayout;
            zones.SelectionChanged += (_, _) => { if (zones.SelectedIndex >= 0) prefs.ReaderTapLayout = zones.SelectedIndex; };
            fields.Children.Add(zones);
            var invertH = AddToggle("左右反转点击区域", prefs.ReaderTapInvertH, value => prefs.ReaderTapInvertH = value);
            var invertV = AddToggle("上下反转点击区域", prefs.ReaderTapInvertV, value => prefs.ReaderTapInvertV = value);
            invertH.IsEnabled = invertV.IsEnabled = prefs.TapToPage;
            tap.Click += (_, _) => zones.IsEnabled = invertH.IsEnabled = invertV.IsEnabled = prefs.TapToPage;
            AddSlider("调暗", prefs.ReaderDim, 0.75, value => prefs.ReaderDim = value);
            AddSlider("护眼（暖色）", prefs.ReaderWarm, 0.6, value => prefs.ReaderWarm = value);
            var numbers = new CheckBox { Content = L.Tr("显示页码"), IsChecked = prefs.ReaderShowPageNumber };
            numbers.Click += (_, _) => prefs.ReaderShowPageNumber = numbers.IsChecked == true;
            fields.Children.Add(numbers);
            var grayscale = new CheckBox { Content = L.Tr("灰度"), IsChecked = prefs.ReaderGrayscale };
            grayscale.Click += (_, _) => prefs.ReaderGrayscale = grayscale.IsChecked == true;
            fields.Children.Add(grayscale);
            var invert = new CheckBox { Content = L.Tr("反色"), IsChecked = prefs.ReaderInvert };
            invert.Click += (_, _) => prefs.ReaderInvert = invert.IsChecked == true;
            fields.Children.Add(invert);
            var reset = new Button { Content = L.Tr("重置滤镜") };
            reset.Click += (_, _) =>
            {
                prefs.ReaderDim = prefs.ReaderWarm = 0;
                prefs.ReaderGrayscale = prefs.ReaderInvert = false;
                displayFlyout.Hide();
            };
            fields.Children.Add(reset);
            displayFlyout.Content = new ScrollViewer { Content = fields, VerticalScrollBarVisibility = ScrollBarVisibility.Auto, MaxHeight = Math.Max(180, root.ActualHeight - 100) };
        };
        displayBtn.Flyout = displayFlyout;

        root.Unloaded+=(_,_)=>{
            lifetime.Cancel();
            hostWindow.Activated -= WindowActivity;
            rotation.Release();
            root.DisplayRequest?.Dispose();
            root.DisplayRequest = null;
        };
        async Task ShowImageAsync(ChapterPage page,Image target,TextBlock error)
        {
            try
            {
                bool? rightHalf = !verticalMode && !UseDualPages() && prefs.ReaderSplitWide
                    ? (effectiveMode == ReaderPageMode.RightToLeft) != secondHalf : null;
                using var stream = await OpenPageStreamAsync(page);
                var image = await ComicPageColors.DecodeAsync(stream, prefs.ReaderGrayscale, prefs.ReaderInvert, prefs.ReaderCrop, lifetime.Token,
                    rightHalf, wide => { if (wide) widePages.Add(page.Index); else widePages.Remove(page.Index); });
                if(!lifetime.IsCancellationRequested) target.Source=image;
            }
            catch(OperationCanceledException) when(lifetime.IsCancellationRequested) { }
            catch(Exception) when (!lifetime.IsCancellationRequested) { error.Text=L.Tr(offline is null ? "加载失败" : "离线文件不可用，请检查存储位置后重试"); }
            catch(Exception) when (lifetime.IsCancellationRequested) { }
        }

        async Task<IRandomAccessStream> OpenPageStreamAsync(ChapterPage page)
        {
            if (offline is not null)
            {
                var path = Park.Engine.Images.DownloadImage.PagePath(offline.DirectoryPath, page.Index,
                    offlineExtensions?[page.Index] ?? ".img");
                return await Task.Run(() =>
                {
                    if (File.GetAttributes(path).HasFlag(FileAttributes.ReparsePoint)) throw new IOException();
                    return File.OpenRead(path).AsRandomAccessStream();
                }, lifetime.Token);
            }
            var bytes = await AppHost.Instance.Images.FetchComicPageAsync(srcManifest, page, lifetime.Token,
                (retry, token) => AppHost.Instance.Sources.ResolveComicPageAsync(item.Source, item.Id, chapterId, page, retry, token));
            return new MemoryStream(bytes, writable: false).AsRandomAccessStream();
        }

        MenuFlyout PageMenu(ChapterPage page) => ComicPageMenu.Create(page, pages, root, hostWindow, OpenPageStreamAsync, lifetime.Token, message =>
        {
            chapterError.Text = message;
            chapterError.Visibility = chromeBar.Visibility = Visibility.Visible;
            ApplyAppearance();
        });

        Grid PageView(ChapterPage page)
        {
            var panel = new Grid { ContextFlyout = PageMenu(page) };
            var image = new Image { Stretch = Stretch.Uniform };
            var error = new TextBlock { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
            panel.Children.Add(image);
            panel.Children.Add(error);
            _ = ShowImageAsync(page, image, error);
            return panel;
        }

        void RecordPage(int index)
        {
            currentIndex=Math.Clamp(index,0,pages.Count-1);
            counter.Text = pageBadge.Text = $"{currentIndex+1} / {pages.Count}";
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(progressButton, $"{L.Tr("阅读进度")} {pageBadge.Text}");
            if(recorded==currentIndex)return;
            recorded=currentIndex;
            _=AppHost.Instance.Library.RecordReadingProgressAsync(item,chapterId,chapterTitle,currentIndex,pages.Count,currentIndex==pages.Count-1);
        }
        int SpreadStart(int index)
        {
            if (!UseDualPages()) return index;
            int firstPair = prefs.ReaderCoverSingle ? 1 : 0;
            return index < firstPair ? index : firstPair + (index - firstPair) / 2 * 2;
        }
        void RenderCurrentSpread(bool animate = false)
        {
            dualBtn.IsEnabled = !verticalMode;
            if(pages.Count==0)return;
            RecordPage(currentIndex);
            if(verticalMode)
            {
                pagedViewport = null;
                if(strip==null){
                    strip=new ComicStrip(pages,currentIndex,ShowImageAsync,RecordPage,PageMenu);
                    if (next is not null) strip.Footer = ParkKit.TonalButton(L.Tr("下一章"), onClick: async () => await OpenChapter(next));
                    canvasHost.Children.Clear();
                    canvasHost.Children.Add(strip);
                } else strip.MoveTo(currentIndex);
                return;
            }
            canvasHost.Children.Clear();
            var start = SpreadStart(currentIndex);
            var dualMode = UseDualPages();
            var showSingleCover = dualMode && AppSettings.Instance.ReaderCoverSingle && start == 0;
            Grid pageContent;
            if (!dualMode || showSingleCover || start + 1 >= pages.Count)
            {
                pageContent = PageView(pages[start]);
            }
            else
            {
                var spreadGrid = new Grid { ColumnSpacing = prefs.ReaderGap, HorizontalAlignment = HorizontalAlignment.Center };
                spreadGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                spreadGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

                var rtl = effectiveMode == ReaderPageMode.RightToLeft;
                var leftPage = rtl ? pages[start + 1] : pages[start];
                var rightPage = rtl ? pages[start] : pages[start + 1];

                var leftImg = PageView(leftPage);
                var rightImg = PageView(rightPage);
                Grid.SetColumn(leftImg, 0);
                Grid.SetColumn(rightImg, 1);
                spreadGrid.Children.Add(leftImg);
                spreadGrid.Children.Add(rightImg);
                pageContent = spreadGrid;
            }
            var viewport = new ScrollViewer { Content = pageContent, ZoomMode = ZoomMode.Enabled, MinZoomFactor = 1,
                MaxZoomFactor = 4, HorizontalScrollMode = ScrollMode.Auto, VerticalScrollMode = ScrollMode.Auto,
                HorizontalScrollBarVisibility = ScrollBarVisibility.Hidden, VerticalScrollBarVisibility = ScrollBarVisibility.Hidden };
            viewport.SizeChanged += (_, size) =>
            {
                pageContent.Width = size.NewSize.Width;
                pageContent.Height = size.NewSize.Height;
            };
            pagedViewport = viewport;
            canvasHost.Children.Add(viewport);
            if (animate && prefs.ReaderAnimate && new Windows.UI.ViewManagement.UISettings().AnimationsEnabled)
            {
                var fade = new DoubleAnimation { From = 0.35, To = 1, Duration = TimeSpan.FromMilliseconds(160) };
                Storyboard.SetTarget(fade, viewport);
                Storyboard.SetTargetProperty(fade, "Opacity");
                var transition = new Storyboard();
                transition.Children.Add(fade);
                transition.Begin();
            }
        }

        var progressFlyout = new Flyout();
        progressFlyout.Opening += (_, _) =>
        {
            var slider = new Slider
            {
                Header = L.Tr("阅读进度"), Minimum = 1, Maximum = pages.Count,
                StepFrequency = 1, SmallChange = 1, LargeChange = 1,
                Width = 220, Value = currentIndex + 1,
            };
            slider.ValueChanged += (_, change) =>
            {
                var index = (int)Math.Round(change.NewValue) - 1;
                if (index == currentIndex) return;
                secondHalf = false;
                currentIndex = index;
                RenderCurrentSpread();
            };
            progressFlyout.Content = slider;
        };
        progressButton.Flyout = progressFlyout;

        void StepPages(int delta)
        {
            if (pages.Count == 0) return;
            if (!verticalMode && !UseDualPages() && prefs.ReaderSplitWide && widePages.Contains(pages[currentIndex].Index) &&
                secondHalf == (delta < 0))
            {
                secondHalf = !secondHalf;
                RenderCurrentSpread(animate: true);
                return;
            }
            int target = currentIndex + delta;
            if (!verticalMode && UseDualPages())
            {
                int start = SpreadStart(currentIndex);
                int stride = prefs.ReaderCoverSingle && start == 0 ? 1 : 2;
                target = delta > 0 ? start + stride : SpreadStart(Math.Max(0, start - 1));
            }
            if (target >= pages.Count) { _ = OpenChapter(next); return; }
            if (target < 0) { _ = OpenChapter(previous); return; }
            secondHalf = delta < 0;
            currentIndex = target;
            RenderCurrentSpread(animate: true);
        }

        prevBtn.Click += (_, _) => StepPages(-1);
        nextBtn.Click += (_, _) => StepPages(1);
        dualBtn.Click += (_, _) => prefs.ReaderDual = UseDualPages() ? "off" : "always";
        root.SizeChanged += (_, e) =>
        {
            if (verticalMode || prefs.ReaderDual != "landscape") return;
            if ((e.PreviousSize.Width > e.PreviousSize.Height) != (e.NewSize.Width > e.NewSize.Height))
                RenderCurrentSpread();
        };

        root.PreviewKeyDown += (_, e) =>
        {
            if (e.Key is VirtualKey.PageDown or VirtualKey.PageUp)
            {
                var direction = e.Key == VirtualKey.PageDown ? 1 : -1;
                if (verticalMode) strip?.ScrollViewport(direction);
                else StepPages(direction);
            }
            else if (e.Key is VirtualKey.Left or VirtualKey.Right or VirtualKey.A or VirtualKey.D)
            {
                var right = e.Key is VirtualKey.Right or VirtualKey.D;
                var rtl = effectiveMode == ReaderPageMode.RightToLeft;
                StepPages(right == rtl ? -1 : 1);
            }
            else if (e.Key == VirtualKey.Space && e.OriginalSource is not Button) StepPages(1);
            else if (e.Key == VirtualKey.F11) NativeWindowHelper.ToggleFullScreen(hostWindow);
            else return;
            e.Handled = true;
        };

        var singleTap = root.DispatcherQueue.CreateTimer();
        singleTap.IsRepeating = false;
        singleTap.Interval = TimeSpan.FromMilliseconds(NativeWindowHelper.GetDoubleClickTime());
        Windows.Foundation.Point tapPoint = default;
        void HandleTap()
        {
            if (!root.IsLoaded) return;
            int delta = 0;
            if (chromeBar.Visibility == Visibility.Collapsed && prefs.TapToPage && canvasHost.ActualWidth > 0 && canvasHost.ActualHeight > 0)
                delta = ReaderTapDelta(tapPoint.X / canvasHost.ActualWidth, tapPoint.Y / canvasHost.ActualHeight,
                    prefs.ReaderTapLayout, verticalMode, (effectiveMode == ReaderPageMode.RightToLeft) != prefs.ReaderTapInvertH, prefs.ReaderTapInvertV);
            if (delta == 0)
            {
                chromeBar.Visibility = chromeBar.Visibility == Visibility.Visible ? Visibility.Collapsed : Visibility.Visible;
                ApplyAppearance();
            }
            else StepPages(delta);
        }
        singleTap.Tick += (_, _) => HandleTap();
        root.Unloaded += (_, _) => singleTap.Stop();
        bool IsCanvasGesture(object source)
        {
            for (var element = source as DependencyObject; element != null && element != canvasHost; element = VisualTreeHelper.GetParent(element))
                if (element is Microsoft.UI.Xaml.Controls.Primitives.ButtonBase or Microsoft.UI.Xaml.Controls.Primitives.ScrollBar) return false;
            return true;
        }
        canvasHost.AddHandler(UIElement.TappedEvent, new TappedEventHandler((_, e) =>
        {
            if (!IsCanvasGesture(e.OriginalSource)) return;
            tapPoint = e.GetPosition(canvasHost);
            if (pagedViewport is null) HandleTap();
            else { singleTap.Stop(); singleTap.Start(); }
            e.Handled = true;
        }), true);
        canvasHost.AddHandler(UIElement.DoubleTappedEvent, new DoubleTappedEventHandler((_, e) =>
        {
            if (pagedViewport is not { } viewport || !IsCanvasGesture(e.OriginalSource)) return;
            singleTap.Stop();
            var point = e.GetPosition(viewport);
            var zoom = viewport.ZoomFactor > 1.01f ? 1f : 2f;
            double scale = zoom / viewport.ZoomFactor;
            viewport.ChangeView((viewport.HorizontalOffset + point.X) * scale - point.X,
                (viewport.VerticalOffset + point.Y) * scale - point.Y, zoom, true);
            e.Handled = true;
        }), true);

        _ = Task.Run(async () =>
        {
            try
            {
                var initialMode = await library.ReadWorkReaderModeAsync(item, lifetime.Token);
                IReadOnlyList<ChapterPage> loaded;
                if(offline!=null)
                {
                    var manifest=Path.Combine(offline.DirectoryPath,"pages.json");
                    if(File.GetAttributes(manifest).HasFlag(FileAttributes.ReparsePoint))throw new IOException();
                    using var pagesFile=File.OpenRead(manifest);
                    using var doc=await System.Text.Json.JsonDocument.ParseAsync(pagesFile,cancellationToken:lifetime.Token);
                    var count=doc.RootElement.GetProperty("count").GetInt32();
                    if(!doc.RootElement.GetProperty("completed").GetBoolean() || count<=0 || count>100000)throw new InvalidDataException();
                    if (doc.RootElement.TryGetProperty("extensions", out var extensions))
                    {
                        if (extensions.GetArrayLength() != count) throw new InvalidDataException();
                        offlineExtensions = extensions.EnumerateArray()
                            .Select(x => x.GetString() ?? throw new InvalidDataException()).ToArray();
                    }
                    loaded=Enumerable.Range(0,count).Select(i=>new ChapterPage(i,null,null,null,[],null,null,null)).ToList();
                }
                else loaded=await AppHost.Instance.Sources.FetchChapterPagesAsync(item.Source,item.Id,chapterId,lifetime.Token);
                root.DispatcherQueue.TryEnqueue(() =>
                {
                    if(lifetime.IsCancellationRequested)return;
                    if (!modeReady) workMode = initialMode;
                    modeReady = true;
                    effectiveMode = workMode ?? prefs.ReaderMode;
                    verticalMode = effectiveMode == ReaderPageMode.Vertical;
                    pages.AddRange(loaded);
                    progressButton.IsEnabled = pages.Count > 1;
                    RenderCurrentSpread();
                    root.Focus(FocusState.Programmatic);
                });
            }
            catch (Exception)
            {
                root.DispatcherQueue.TryEnqueue(() =>
                {
                    if(!lifetime.IsCancellationRequested) canvasHost.Children.Add(ParkKit.EmptyState("\uE783",L.Tr(offline==null?"加载失败":"离线文件不可用，请检查存储位置后重试"),item.Title));
                });
            }
        });

        return root;
    }

    private static int ReaderTapDelta(double x, double y, int layout, bool vertical, bool mirrorX, bool mirrorY)
    {
        if (mirrorX) x = 1 - x;
        if (mirrorY) y = 1 - y;
        if (layout == 0) layout = vertical ? 2 : 1;
        const double third = 1.0 / 3;
        bool middleX = x >= third && x <= 2 * third;
        bool middleY = y >= third && y <= 2 * third;
        return layout switch
        {
            1 => middleX ? 0 : x < third ? -1 : 1,
            2 when middleX && middleY => 0,
            2 => y < third || (x < third && y <= 2 * third) ? -1 : 1,
            3 => y < third ? 0 : x < third ? -1 : 1,
            4 => !middleX ? 1 : y > 2 * third ? -1 : 0,
            _ => 0,
        };
    }

    private static async Task ShowNovelTypographyAsync(FrameworkElement anchor, Action redraw)
    {
        var prefs = AppSettings.Instance;
        var fields = new StackPanel { Spacing = 10 };
        var families = new[] { "system", "serif", "monospace" };
        var font = new ComboBox { Header = L.Tr("字体"),
            ItemsSource = new[] { L.Tr("系统字体"), L.Tr("衬线字体"), L.Tr("等宽字体") },
            SelectedIndex = Math.Max(0, Array.IndexOf(families, prefs.NovelFont)) };
        fields.Children.Add(font);
        NumberBox Number(string label, double value, double min, double max, double step)
        {
            var box = new NumberBox { Header = L.Tr(label), Value = value, Minimum = min, Maximum = max,
                SmallChange = step, SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Inline };
            fields.Children.Add(box);
            return box;
        }
        CheckBox Check(string label, bool value)
        {
            var toggle = new CheckBox { Content = L.Tr(label), IsChecked = value };
            fields.Children.Add(toggle);
            return toggle;
        }
        var size = Number("字号", prefs.NovelFontSize, 12, 42, 1);
        var line = Number("行距", prefs.NovelLineHeight, 1.2, 2.8, .1);
        var letter = Number("字距", prefs.NovelLetterSpacing, 0, 4, .25);
        var margin = Number("页边距", prefs.NovelMargin, 8, 48, 1);
        var gap = Number("段间距", prefs.NovelParagraphGap, 0, 36, 1);
        var bold = Check("粗体", prefs.NovelBold);
        var justify = Check("两端对齐", prefs.NovelJustify);
        var indent = Check("首行缩进", prefs.NovelIndent);
        var awake = Check("阅读时保持屏幕常亮", prefs.NovelKeepScreenOn);
        var feedback = new TextBlock { TextWrapping = TextWrapping.Wrap };
        fields.Children.Add(feedback);
        var dialog = new ContentDialog { XamlRoot = anchor.XamlRoot, Title = L.Tr("阅读设置"),
            Content = new ScrollViewer { Content = fields, VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                MaxHeight = Math.Max(180, anchor.ActualHeight * .65) },
            PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消") };
        dialog.PrimaryButtonClick += async (_, args) =>
        {
            var deferral = args.GetDeferral();
            try
            {
                if (font.SelectedIndex < 0 || !new[] { size, line, letter, margin, gap }.All(box => double.IsFinite(box.Value)))
                {
                    args.Cancel = true;
                    return;
                }
                prefs.NovelFont = families[font.SelectedIndex];
                prefs.NovelFontSize = (int)Math.Round(size.Value);
                prefs.NovelLineHeight = line.Value;
                prefs.NovelLetterSpacing = letter.Value;
                prefs.NovelMargin = margin.Value;
                prefs.NovelParagraphGap = gap.Value;
                prefs.NovelBold = bold.IsChecked == true;
                prefs.NovelJustify = justify.IsChecked == true;
                prefs.NovelIndent = indent.IsChecked == true;
                prefs.NovelKeepScreenOn = awake.IsChecked == true;
                await prefs.FlushAsync();
                redraw();
            }
            catch (Exception) { args.Cancel = true; feedback.Text = L.Tr("保存失败，请重试"); }
            finally { deferral.Complete(); }
        };
        await dialog.ShowAsync();
    }

    private sealed record NovelChoice(string Label, int Index);

    private static async Task<int?> ChooseNovelLocationAsync(FrameworkElement owner, string title, string prompt,
        bool allowReverse, Func<string, bool, IEnumerable<NovelChoice>> options)
    {
        var query = new TextBox { Header = L.Tr(prompt) };
        var reverse = new CheckBox { Content = L.Tr("倒序"), Visibility = allowReverse ? Visibility.Visible : Visibility.Collapsed };
        var list = new ListView { DisplayMemberPath = nameof(NovelChoice.Label), IsItemClickEnabled = true,
            MaxHeight = Math.Clamp(owner.ActualHeight * .45, 120, 440) };
        var empty = new TextBlock { Text = L.Tr("没有结果") };
        var body = new StackPanel { Spacing = 8 };
        foreach (var control in new UIElement[] { query, reverse, list, empty }) body.Children.Add(control);
        var dialog = new ContentDialog { XamlRoot = owner.XamlRoot, Title = L.Tr(title), Content = body,
            PrimaryButtonText = L.Tr("打开"), CloseButtonText = L.Tr("取消"), IsPrimaryButtonEnabled = false };
        int? selected = null;
        void Filter()
        {
            var items = options(query.Text.Trim(), reverse.IsChecked == true).ToArray();
            list.ItemsSource = items;
            dialog.IsPrimaryButtonEnabled = false;
            empty.Visibility = items.Length == 0 && query.Text.Length > 0 ? Visibility.Visible : Visibility.Collapsed;
        }
        query.TextChanged += (_, _) => Filter();
        reverse.Click += (_, _) => Filter();
        list.SelectionChanged += (_, _) => dialog.IsPrimaryButtonEnabled = list.SelectedItem is NovelChoice;
        list.ItemClick += (_, e) => { selected = ((NovelChoice)e.ClickedItem).Index; dialog.Hide(); };
        dialog.PrimaryButtonClick += (_, _) => selected = (list.SelectedItem as NovelChoice)?.Index;
        Filter();
        await dialog.ShowAsync();
        return selected;
    }

    public static FrameworkElement CreateNovelReaderView(
        WorkDetail detail,
        string chapterId,
        string chapterTitle,
        MainWindow hostWindow, int? requestedOffset = null)
    {
        var c = ParkTheme.Current;
        var twoCol = AppSettings.Instance.NovelTwoColumn;
        SpeechSynthesizer? synth = null;
        var ttsAudioHost = new MediaPlayerElement { Width = 0, Height = 0 };
        var speechAudio = new DesktopAudio(ttsAudioHost, hostWindow);

        var outer = new ReaderSurface { Padding = new Thickness(28, 16, 28, 20), RowSpacing = 14 };
        outer.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        outer.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        var toolbar = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        var colToggle = ParkKit.TonalButton(twoCol ? L.Tr("双栏书页") : L.Tr("单栏限宽"), "\uE8FD");
        var typeButton = ParkKit.TonalButton(L.Tr("阅读设置"), "\uE8D2");
        var aids = ParkKit.TonalButton(L.Tr("阅读辅助"), "\uE712");
        var ttsBtn = ParkKit.TonalButton(L.Tr("朗读本章"), "\uE767");
        outer.RefreshLabels = () =>
        {
            ParkKit.SetTonalButtonLabel(colToggle, L.Tr(twoCol ? "双栏书页" : "单栏限宽"));
            ParkKit.SetTonalButtonLabel(typeButton, L.Tr("阅读设置"));
            ParkKit.SetTonalButtonLabel(ttsBtn, L.Tr("朗读本章"));
        };
        toolbar.Children.Add(ParkKit.SerifHeader(chapterTitle, 20));
        toolbar.Children.Add(colToggle);
        toolbar.Children.Add(typeButton);
        toolbar.Children.Add(aids);
        toolbar.Children.Add(ttsBtn);
        toolbar.Children.Add(ttsAudioHost);
        outer.Children.Add(toolbar);

        var bodyHost = new Border
        {
            Background = c.Card,
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(14),
            Padding = new Thickness(32, 26, 32, 26),
        };
        Grid.SetRow(bodyHost, 1);
        outer.Children.Add(bodyHost);

        TextChapterData? loadedText = null;

        void SyncNovelDisplayRequest()
        {
            if (outer.IsLoaded && loadedText is not null && hostWindow.IsActiveWindow && !hostWindow.IsGated && AppSettings.Instance.NovelKeepScreenOn)
                outer.DisplayRequest ??= ReadingDisplayRequest.Acquire(L.Tr("阅读时保持屏幕常亮"));
            else
            {
                outer.DisplayRequest?.Dispose();
                outer.DisplayRequest = null;
            }
        }
        void NovelActivation(object sender, WindowActivatedEventArgs args) => SyncNovelDisplayRequest();
        void NovelPreference(SettingsDomain domain, string key)
        {
            if (key == "novelKeepScreenOn") outer.DispatcherQueue.TryEnqueue(SyncNovelDisplayRequest);
        }
        outer.Loaded += (_, _) =>
        {
            hostWindow.Activated += NovelActivation;
            AppSettings.Instance.Changed += NovelPreference;
            SyncNovelDisplayRequest();
        };

        int sourceOffset = 0;
        void RenderNovel()
        {
            if (loadedText is null) return;
            var margin = AppSettings.Instance.NovelMargin;
            bodyHost.Padding = new Thickness(margin, 26, margin, 26);
            var length = loadedText.FullText.Length;
            bodyHost.Child = new NovelTextView(loadedText, twoCol, sourceOffset, updated =>
            {
                sourceOffset = updated;
                _ = AppHost.Instance.Library.RecordReadingProgressAsync(
                    detail.Item, chapterId, chapterTitle, updated, length + 1, updated == length);
            });
        }

        var lifetime = new CancellationTokenSource();
        var token = lifetime.Token;
        var chapterMenu = new MenuFlyout();
        aids.Flyout = chapterMenu;
        var chapters = detail.Chapters ?? ChapterInfo.ReadDirectory(detail.Item.RawJson) ?? [];
        var chapterIndex = chapters.ToList().FindIndex(c => c.Id == chapterId);
        void AddNovelAction(string label, Func<Task> action, bool enabled = true)
        {
            var item = new MenuFlyoutItem { Text = L.Tr(label), IsEnabled = enabled };
            item.Click += async (_, _) =>
            {
                try { await action(); }
                catch (Exception)
                {
                    if (!outer.IsLoaded || outer.XamlRoot is null) return;
                    await new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("保存失败，请重试"),
                        CloseButtonText = L.Tr("关闭") }.ShowAsync();
                }
            };
            chapterMenu.Items.Add(item);
        }
        async Task SeekNovel(int offset)
        {
            if (loadedText is null) return;
            int length = loadedText.FullText.Length;
            await AppHost.Instance.Library.RecordReadingProgressAsync(detail.Item, chapterId, chapterTitle,
                offset, length + 1, offset == length);
            if (!outer.IsLoaded) return;
            sourceOffset = offset;
            RenderNovel();
        }
        void OpenNovel(int at)
        {
            if (at == chapterIndex || !outer.IsLoaded) return;
            var chapter = chapters[at];
            hostWindow.NavigatePrimary(() => CreateNovelReaderView(detail, chapter.Id, chapter.Title, hostWindow), recordHistory: false);
        }
        AddNovelAction("章节目录", async () =>
        {
            var choices = chapters.Select((ch, at) => new NovelChoice(ch.Title, at));
            var at = await ChooseNovelLocationAsync(outer, "章节目录", "搜索章节", true, (query, reverse) =>
                (reverse ? choices.Reverse() : choices).Where(x => x.Label.Contains(query, StringComparison.OrdinalIgnoreCase)));
            if (at is int index) OpenNovel(index);
        }, chapters.Count > 0);
        AddNovelAction("上一章", () => { OpenNovel(chapterIndex - 1); return Task.CompletedTask; }, chapterIndex > 0);
        AddNovelAction("下一章", () => { OpenNovel(chapterIndex + 1); return Task.CompletedTask; }, chapterIndex >= 0 && chapterIndex + 1 < chapters.Count);
        AddNovelAction("本章搜索", async () =>
        {
            if (loadedText is null) return;
            var text = loadedText.FullText;
            IEnumerable<NovelChoice> Matches(string term, bool reverse) =>
                NovelSearch.Find(text, term).Select(hit => new NovelChoice(hit.Preview, hit.Offset));
            var match = await ChooseNovelLocationAsync(outer, "本章搜索", "搜索正文", false, Matches);
            if (match is int at && outer.IsLoaded) await SeekNovel(at);
        });
        AddNovelAction("标记本章已读", async () => { if (loadedText != null) await SeekNovel(loadedText.FullText.Length); });

        async Task WriteNote(NoteEntry entry, long? previous, bool remove = false)
        {
            if (token.IsCancellationRequested || !outer.IsLoaded) return;
            var key = new Park.Native.Bindings.ChapterKey(detail.Item.Source, detail.Item.Id, entry.ChapterId);
            await AppHost.Instance.Database.ChangeNovelNoteAsync(key, entry, previous, remove, token);
        }
        async Task EditNote(NoteEntry entry, long? previous)
        {
            var field = new TextBox { Header = L.Tr("备注"), Text = entry.Note, AcceptsReturn = true,
                TextWrapping = TextWrapping.Wrap, MaxLength = 20000 };
            var dialog = new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr(previous.HasValue ? "编辑" : "备注"),
                Content = field, PrimaryButtonText = L.Tr("保存"), CloseButtonText = L.Tr("取消") };
            if (await dialog.ShowAsync() == ContentDialogResult.Primary)
                await WriteNote(entry with { Note = field.Text,
                        Time = Math.Max(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), (previous ?? 0) + 1) }, previous);
        }
        async Task CreateNote(bool bookmark)
        {
            if (loadedText is null || bodyHost.Child is not NovelTextView view) return;
            var range = bookmark ? (sourceOffset, "") : view.SelectedRange();
            if (range is not { } selected)
            {
                await new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("添加标注"),
                    Content = L.Tr("请先选择正文中的文字。"), CloseButtonText = L.Tr("关闭") }.ShowAsync();
                return;
            }
            await EditNote(new NoteEntry(Guid.NewGuid().ToString(), detail.Item.Source + ":" + detail.Item.Id,
                chapterId, selected.Item1, selected.Item2, "", DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()), null);
        }
        AddNovelAction("添加书签", () => CreateNote(true));
        AddNovelAction("添加标注", () => CreateNote(false));
        AddNovelAction("书签与标注", async () =>
        {
            var entries = await AppHost.Instance.Database.NovelWorkNotesAsync(detail.Item.Source, detail.Item.Id, token);
            if (!outer.IsLoaded) return;
            var list = new ListView { MaxHeight = 360, SelectionMode = ListViewSelectionMode.Single };
            foreach (var entry in entries)
            {
                var title = chapters.FirstOrDefault(ch => ch.Id == entry.ChapterId)?.Title ?? entry.ChapterId;
                list.Items.Add(new ListViewItem { Tag = entry, Content = new TextBlock {
                    Text = $"{title} · {entry.Offset} {entry.Quote} {entry.Note}".TrimEnd(),
                    MaxLines = 3, TextWrapping = TextWrapping.Wrap, TextTrimming = TextTrimming.CharacterEllipsis } });
            }
            var actions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
            var edit = new Button { Content = L.Tr("编辑"), IsEnabled = false };
            var delete = new Button { Content = L.Tr("删除"), IsEnabled = false };
            actions.Children.Add(edit); actions.Children.Add(delete);
            var panel = new StackPanel { Spacing = 8 };
            if (entries.Length == 0) panel.Children.Add(new TextBlock { Text = L.Tr("暂无书签与标注") });
            else { panel.Children.Add(list); panel.Children.Add(actions); }
            var dialog = new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("书签与标注"), Content = panel,
                PrimaryButtonText = L.Tr("打开"), IsPrimaryButtonEnabled = false, CloseButtonText = L.Tr("关闭") };
            list.SelectionChanged += (_, _) => edit.IsEnabled = delete.IsEnabled = dialog.IsPrimaryButtonEnabled = list.SelectedItem != null;
            bool editing = false, removing = false;
            edit.Click += (_, _) => { editing = true; dialog.Hide(); };
            delete.Click += (_, _) => { removing = true; dialog.Hide(); };
            var result = await dialog.ShowAsync();
            if (!outer.IsLoaded || (list.SelectedItem as ListViewItem)?.Tag is not NoteEntry selected) return;
            if (editing) await EditNote(selected, selected.Time);
            else if (removing)
            {
                var confirm = new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("删除"),
                    Content = selected.Quote.Length > 0 ? selected.Quote : selected.Note,
                    PrimaryButtonText = L.Tr("删除"), CloseButtonText = L.Tr("取消") };
                if (await confirm.ShowAsync() == ContentDialogResult.Primary) await WriteNote(selected, selected.Time, true);
            }
            else if (result == ContentDialogResult.Primary)
            {
                var ch = chapters.FirstOrDefault(c => c.Id == selected.ChapterId);
                if (ch == null)
                    await new ContentDialog { XamlRoot = outer.XamlRoot, Title = L.Tr("章节已不在当前目录中"),
                        CloseButtonText = L.Tr("关闭") }.ShowAsync();
                else if (ch.Id == chapterId && loadedText != null)
                    await SeekNovel((int)Math.Clamp(selected.Offset, 0, loadedText.FullText.Length));
                else hostWindow.NavigatePrimary(() => CreateNovelReaderView(detail, ch.Id, ch.Title, hostWindow,
                    (int)Math.Clamp(selected.Offset, 0, int.MaxValue)), recordHistory: false);
            }
        });

        typeButton.Click += async (_, _) => await ShowNovelTypographyAsync(outer, RenderNovel);
        colToggle.Click += (_, _) =>
        {
            twoCol = !twoCol;
            AppSettings.Instance.NovelTwoColumn = twoCol;
            ParkKit.SetTonalButtonLabel(colToggle, L.Tr(twoCol ? "双栏书页" : "单栏限宽"));
            RenderNovel();
        };

        ttsBtn.Click += async (_, _) =>
        {
            if (loadedText is null) return;
            if (synth is not null)
            {
                ttsAudioHost.MediaPlayer?.Pause();
                synth.Dispose();
                synth = null;
                return;
            }
            try
            {
                var current = synth = new SpeechSynthesizer();
                var textSample = loadedText.FullText.Length > 4000 ? loadedText.FullText[..4000] : loadedText.FullText;
                var speechStream = await synth.SynthesizeTextToStreamAsync(textSample);
                if (synth != current || hostWindow.IsGated) { speechStream.Dispose(); return; }
                speechAudio.Player.Source = MediaSource.CreateFromStream(speechStream, speechStream.ContentType);
                speechAudio.Play();
            }
            catch { /* TTS voice unavailable on stripped OS */ }
        };

        outer.Unloaded += (_, _) =>
        {
            hostWindow.Activated -= NovelActivation;
            AppSettings.Instance.Changed -= NovelPreference;
            outer.DisplayRequest?.Dispose();
            outer.DisplayRequest = null;
            lifetime.Cancel();
            synth?.Dispose();
            synth = null;
            speechAudio.Dispose();
        };

        _ = LoadNovel();
        async Task LoadNovel()
        {
            try
            {
                var host = AppHost.Instance;
                var data = await host.Sources.FetchNovelChapterAsync(detail.Item.Source, detail.Item.Id, chapterId, token);
                var positions = await host.Library.GetChapterProgressAsync(detail.Item.Source, detail.Item.Id, token);
                token.ThrowIfCancellationRequested();
                if (positions.TryGetValue(chapterId, out var existing) && (existing.ProgressUpdatedAt != null || existing.PageCount > 0))
                    sourceOffset = Math.Clamp(existing.LastPage, 0, data.FullText.Length);
                if (requestedOffset is int anchor) sourceOffset = Math.Clamp(anchor, 0, data.FullText.Length);
                await host.Library.RecordReadingProgressAsync(detail.Item, chapterId, chapterTitle, sourceOffset,
                    data.FullText.Length + 1, existing?.Read == true || (sourceOffset > 0 && sourceOffset == data.FullText.Length), token);
                token.ThrowIfCancellationRequested();
                loadedText = data;
                RenderNovel();
                SyncNovelDisplayRequest();
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { }
            catch (Exception)
            {
                if (token.IsCancellationRequested) return;
                var failure = new StackPanel { Spacing = 8 };
                failure.Children.Add(ParkKit.EmptyState("\uE783", L.Tr("加载失败"), chapterTitle));
                var retry = ParkKit.TonalButton(L.Tr("重试"));
                retry.Click += async (_, _) => { retry.IsEnabled = false; await LoadNovel(); };
                failure.Children.Add(retry);
                bodyHost.Child = failure;
            }
        }

        return outer;
    }

    public static FrameworkElement CreateMediaPlayerView(
        WorkDetail detail,
        string episodeId,
        string episodeTitle,
        int startPositionSec,
        MainWindow hostWindow, bool offline = false, AppSettings.PlaybackHistoryScope? queueScope = null,
        Action<FrameworkElement>? replaceEpisode = null)
    {
        var c = ParkTheme.Current;
        var rootGrid = new ReaderSurface { ColumnSpacing = 18, Padding = new Thickness(20, 14, 20, 20), IsTabStop = true };
        rootGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        rootGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(280) });

        var stageCol = new Grid { RowSpacing = 12 };
        stageCol.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        stageCol.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

        var playerElement = new MediaPlayerElement
        {
            AreTransportControlsEnabled = true,
            AutoPlay = false,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            VerticalAlignment = VerticalAlignment.Stretch,
        };

        var audio = new DesktopAudio(playerElement, hostWindow);
        var videoFrame = new Border
        {
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(255, 0, 0, 0)),
            CornerRadius = new CornerRadius(12),
            Child = playerElement,
        };
        stageCol.Children.Add(videoFrame);

        var controlsBar = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10 };
        controlsBar.Children.Add(ParkKit.SerifHeader($"{detail.Item.Title} · {episodeTitle}", 18));

        var pipBtn = ParkKit.TonalButton(L.Tr("置顶画中画"), "\uE8A7", onClick: () => hostWindow.TogglePlayerOverlay(videoFrame));
        var theaterBtn = ParkKit.TonalButton(L.Tr("剧场宽屏"), "\uE740", onClick: () =>
        {
            rootGrid.ColumnDefinitions[1].Width = rootGrid.ColumnDefinitions[1].Width.Value > 0
                ? new GridLength(0)
                : new GridLength(280);
        });
        controlsBar.Children.Add(pipBtn);
        controlsBar.Children.Add(theaterBtn);
        Grid.SetRow(controlsBar, 1);
        stageCol.Children.Add(controlsBar);
        rootGrid.Children.Add(stageCol);

        // Right Episode Sidebar
        var epRows = detail.EffectiveChapters.Select(ep =>
        {
            var captured = ep;
            return (UIElement)ParkKit.TonalButton(
                ep.Title,
                selected: ep.Id == episodeId,
                onClick: async () =>
                {
                    if (captured.Id == episodeId) return;
                    try
                    {
                        var progress = await AppHost.Instance.Library.GetChapterProgressAsync(detail.Item.Source, detail.Item.Id);
                        if (rootGrid.IsLoaded)
                        {
                            FrameworkElement Create() => CreateMediaPlayerView(detail, captured.Id, captured.Title,
                                progress.GetValueOrDefault(captured.Id)?.Position ?? 0, hostWindow, offline, queueScope, replaceEpisode);
                            if (replaceEpisode is null) hostWindow.NavigatePrimary(Create, recordHistory: false);
                            else replaceEpisode(Create());
                        }
                    }
                    catch (Exception error) { Park.Core.Diagnostics.AppLog.Instance.Error(error, action: "videos"); }
                });
        });
        var epSidebar = new ScrollViewer { Content = ParkKit.RowGroupCard(L.Tr("播放"), epRows) };
        rootGrid.RefreshLabels = () =>
        {
            ParkKit.SetTonalButtonLabel(pipBtn, L.Tr("置顶画中画"));
            ParkKit.SetTonalButtonLabel(theaterBtn, L.Tr("剧场宽屏"));
            epSidebar.Content = ParkKit.RowGroupCard(L.Tr("播放"), epRows);
        };
        Grid.SetColumn(epSidebar, 1);
        rootGrid.Children.Add(epSidebar);

        Park.Native.VideoPlayback? playback = null;
        var historyScope = queueScope ?? AppSettings.Instance.BeginPlaybackHistory();
        double savedPlaybackRate = 1.0;
        uint? speedPointer = null;

        // Desktop video shortcuts: Space/K play/pause, Left/Right 10s seek, Up/Down 5% volume, M mute, F fullscreen, Hold Right/Pointer 2x speed
        rootGrid.KeyDown += (_, e) =>
        {
            var mp = playerElement.MediaPlayer;
            if (mp is null) return;
            switch (e.Key)
            {
                case VirtualKey.Space or VirtualKey.K:
                    e.Handled = true;
                    if (mp.PlaybackSession.PlaybackState == Windows.Media.Playback.MediaPlaybackState.Playing) mp.Pause();
                    else audio.Play();
                    break;
                case VirtualKey.Right:
                    e.Handled = true;
                    mp.PlaybackSession.Position += TimeSpan.FromSeconds(10);
                    break;
                case VirtualKey.Left:
                    e.Handled = true;
                    var nextPos = mp.PlaybackSession.Position - TimeSpan.FromSeconds(10);
                    mp.PlaybackSession.Position = nextPos < TimeSpan.Zero ? TimeSpan.Zero : nextPos;
                    break;
                case VirtualKey.Up:
                    e.Handled = true;
                    mp.Volume = Math.Clamp(mp.Volume + 0.05, 0.0, 1.0);
                    break;
                case VirtualKey.Down:
                    e.Handled = true;
                    mp.Volume = Math.Clamp(mp.Volume - 0.05, 0.0, 1.0);
                    break;
                case VirtualKey.M:
                    e.Handled = true;
                    mp.IsMuted = !mp.IsMuted;
                    break;
                case VirtualKey.F:
                    e.Handled = true;
                    NativeWindowHelper.ToggleFullScreen(hostWindow);
                    break;
            }
        };

        void EndTemporarySpeed()
        {
            if (speedPointer is null) return;
            speedPointer = null;
            if (playerElement.MediaPlayer is { } mp) mp.PlaybackSession.PlaybackRate = savedPlaybackRate;
            videoFrame.ReleasePointerCaptures();
        }
        videoFrame.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, e) =>
        {
            if (speedPointer is null && e.GetCurrentPoint(videoFrame).Properties.IsRightButtonPressed &&
                playerElement.MediaPlayer is { } mp && mp.PlaybackSession.PlaybackState==Windows.Media.Playback.MediaPlaybackState.Playing &&
                videoFrame.CapturePointer(e.Pointer))
            {
                speedPointer = e.Pointer.PointerId;
                savedPlaybackRate = mp.PlaybackSession.PlaybackRate;
                mp.PlaybackSession.PlaybackRate = 2.0;
                e.Handled = true;
            }
        }),true);
        void EndPointer(object sender, PointerRoutedEventArgs args)
        {
            if (args.Pointer.PointerId == speedPointer) EndTemporarySpeed();
        }
        videoFrame.AddHandler(UIElement.PointerReleasedEvent,new PointerEventHandler(EndPointer),true);
        videoFrame.PointerCaptureLost += EndPointer;
        videoFrame.PointerCanceled += EndPointer;

        var cancellation = new CancellationTokenSource();
        var token = cancellation.Token;
        var liveSource=!offline?AppHost.Instance.Sources.GetSource(detail.Item.Source):null;
        var isLive=liveSource?.Manifest.Category=="live"&&liveSource.Manifest.Capabilities.Videos;
        if(isLive){
            var manager=AppHost.Instance.LiveCaptures;var button=ParkKit.TonalButton(L.Tr("开始录制"));var note=new TextBlock{VerticalAlignment=VerticalAlignment.Center,TextWrapping=TextWrapping.Wrap};
            controlsBar.Children.Add(button);controlsBar.Children.Add(note);
            var timer=new DispatcherTimer{Interval=TimeSpan.FromMilliseconds(500)};bool changing=false;string? startedHere=null;
            void Refresh(){
                var mine=manager.FindRoom(detail.Item.Source,detail.Item.Id)!=null;
                if(startedHere!=null&&!mine&&manager.Failed(startedHere))note.Text=L.Tr("录制失败，已保存已有内容");
                ParkKit.SetTonalButtonLabel(button,L.Tr(mine?"停止录制":"开始录制"));button.IsEnabled=!changing&&(mine||playback?.OffersRecording==true);
            }
            timer.Tick+=(_,_)=>Refresh();rootGrid.Loaded+=(_,_)=>{Refresh();timer.Start();};rootGrid.Unloaded+=(_,_)=>timer.Stop();
            button.Click+=async(_,_)=>{
                if(changing||token.IsCancellationRequested)return;
                changing=true;Refresh();
                try{
                    var job=manager.FindRoom(detail.Item.Source,detail.Item.Id);
                    if(job!=null){if(await manager.StopAsync(job))note.Text=L.Tr("录制已完成");}
                    else if(playback is {} selected){
                        startedHere=await manager.StartAsync(detail.Item.Source,detail.Item.Id,
                            ct=>selected.HasUnusedCaptureGrant?selected.CreateCaptureAsync(AppPaths.DatabaseFile,detail.Item.Title,AppSettings.Instance.DownloadDirectory,ct):
                                AppHost.Instance.Sources.RenewLiveCaptureAsync(detail.Item,AppSettings.Instance.DownloadDirectory,ct),token);
                        if(!token.IsCancellationRequested)note.Text=L.Tr("已开始录制，可在下载页管理");
                    }
                }catch(OperationCanceledException)when(token.IsCancellationRequested){}
                catch{if(!token.IsCancellationRequested)note.Text=L.Tr("录制失败，已保存已有内容");}
                finally{changing=false;if(!token.IsCancellationRequested)Refresh();}
            };
        }
        var opened = false;
        audio.Player.MediaOpened += (sender, _) => rootGrid.DispatcherQueue.TryEnqueue(() =>
        {
            if (token.IsCancellationRequested) return;
            opened = true;
            if (startPositionSec > 0 && sender.PlaybackSession.CanSeek)
                sender.PlaybackSession.Position = TimeSpan.FromSeconds(startPositionSec);
            audio.Play();
        });
        void SavePosition()
        {
            if (opened && playerElement.MediaPlayer is { } mp)
            {
                var posSec = (int)mp.PlaybackSession.Position.TotalSeconds;
                var durSec = (int)mp.PlaybackSession.NaturalDuration.TotalSeconds;
                Park.Core.Lifecycle.PendingDisposals.Instance.Add(AppHost.Instance.Library.RecordPlaybackPositionAsync(detail.Item, episodeId, episodeTitle, posSec, durSec, false, historyScope: historyScope));
            }
        }
        void PlaybackWindowActivity(object sender, WindowActivatedEventArgs e)
        {
            if (e.WindowActivationState != WindowActivationState.Deactivated) return;
            EndTemporarySpeed();
            SavePosition();
        }
        rootGrid.Loaded += (_, _) => hostWindow.Activated += PlaybackWindowActivity;
        rootGrid.Unloaded += (_, _) =>
        {
            cancellation.Cancel();
            hostWindow.Activated -= PlaybackWindowActivity;
            EndTemporarySpeed();
            SavePosition();
            audio.Dispose();
            playback?.Dispose();
        };

        _ = Task.Run(async () =>
        {
            try
            {
                var session = offline
                    ? await Park.Native.VideoPlayback.OpenOfflineAsync(AppPaths.DatabaseFile,
                        new Park.Native.Bindings.ChapterKey(detail.Item.Source, detail.Item.Id, episodeId), token)
                    : await AppHost.Instance.Sources.OpenVideoAsync(detail.Item.Source, detail.Item.Id, episodeId, token);
                if (!rootGrid.DispatcherQueue.TryEnqueue(() =>
                {
                    if (token.IsCancellationRequested) { session.Dispose(); return; }
                    playback = session;
                    audio.Player.Source = MediaSource.CreateFromUri(session.Address);
                    rootGrid.Focus(FocusState.Programmatic);
                })) session.Dispose();
            }
            catch (Exception) when (token.IsCancellationRequested) { }
            catch (Exception ex)
            {
                Park.Core.Diagnostics.AppLog.Instance.Error(ex, site: detail.Item.Source, action: "videos");
                rootGrid.DispatcherQueue.TryEnqueue(() =>
                {
                    if (!token.IsCancellationRequested)
                        videoFrame.Child = new TextBlock { Text = L.Tr("加载失败"), HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
                });
            }
        });

        return rootGrid;
    }
}