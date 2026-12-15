using System.Collections.Concurrent;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Views;

internal static class DiscoveryFeed
{
    private sealed class DiscoveryFeedSession
    {
        public required string ContextKey { get; init; }
        public List<WorkItem> Items { get; } = [];
        public HashSet<string> SeenUids { get; } = new(StringComparer.Ordinal);
        public HashSet<string> SeenCursors { get; } = new(StringComparer.Ordinal);
        public int FirstBatchSize { get; set; }
        public double LockedAspect { get; set; } = CoverLayoutHelper.PortraitAspect;
        public int NextPage { get; set; } = 1;
        public string? Cursor { get; set; }
        public bool HasNext { get; set; } = true;
        public bool Initialized { get; set; }
        public int EmptyPages { get; set; }
        public bool AutoPaused { get; set; }
        public Exception? LastError { get; set; }

        public void Reset()
        {
            Items.Clear();
            SeenUids.Clear();
            SeenCursors.Clear();
            FirstBatchSize = 0;
            NextPage = 1;
            Cursor = null;
            HasNext = true;
            Initialized = false;
            AutoPaused = false;
            EmptyPages = 0;
            LastError = null;
        }
    }

    private static readonly ConcurrentDictionary<string, DiscoveryFeedSession> Sessions = new(StringComparer.Ordinal);
    private static readonly SemaphoreSlim ShelfLoadGate = new(3, 3);
    private static bool _hooksAttached;

    private static void EnsureHooks()
    {
        if (_hooksAttached) return;
        _hooksAttached = true;
        AppSettings.Instance.Changed += (_, key) =>
        {
            if (key is "proxy" or "dataSavingMode" or "homeDimension" or "homeMedia")
                InvalidateAll();
        };
        AppHost.Instance.Sources.SourcesChanged += InvalidateAll;
    }

    internal static void InvalidateAll() => Sessions.Clear();

    internal static void InvalidateSource(string sourceKey) => Sessions.TryRemove(sourceKey, out _);

    private static string BuildContextKey(string sourceKey)
    {
        try
        {
            return $"{AppSettings.Instance.Proxy}|{AppHost.Instance.Sources.SubscriptionContext(sourceKey)}";
        }
        catch
        {
            var sha = AppHost.Instance.Sources.GetSource(sourceKey)?.ScriptSha256 ?? string.Empty;
            return $"{AppSettings.Instance.Proxy}|{sha}";
        }
    }

    private static DiscoveryFeedSession GetOrCreateSession(string sourceKey, double defaultAspect)
    {
        EnsureHooks();
        var ctx = BuildContextKey(sourceKey);
        return Sessions.AddOrUpdate(
            sourceKey,
            _ => new DiscoveryFeedSession { ContextKey = ctx, LockedAspect = defaultAspect },
            (_, existing) => existing.ContextKey == ctx
                ? existing
                : new DiscoveryFeedSession { ContextKey = ctx, LockedAspect = defaultAspect });
    }

    internal static FrameworkElement Create(
        string source,
        WorkNavigationCallbacks actions,
        DiscoveryTitles titles,
        List<Action> reload,
        Action? onEnterSite = null)
    {
        var rec = AppHost.Instance.Sources.GetSource(source);
        var manifest = rec?.Manifest;
        var isLive = manifest?.Category == "live";
        var defaultAspect = CoverLayoutHelper.DefaultAspect(manifest?.Type, manifest?.Category);
        var session = GetOrCreateSession(source, defaultAspect);

        var shelf = new Grid
        {
            HorizontalAlignment = HorizontalAlignment.Stretch,
            MinHeight = CoverLayoutHelper.EstimatedShelfHeight(
                CoverLayoutHelper.ComputeShelfCardWidth(1120, session.LockedAspect),
                session.LockedAspect,
                isLive),
        };

        var scroller = new HorizontalShelfScroller(allowPlainWheelHorizontal: false, showScrollBar: false);
        var cardRow = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 10,
            Padding = new Thickness(0, 2, 0, 6),
        };
        var tailHost = new Grid
        {
            Width = 112,
            VerticalAlignment = VerticalAlignment.Center,
            Padding = new Thickness(8, 12, 8, 12),
        };
        scroller.ShelfContent = cardRow;

        var renderedUids = new HashSet<string>(StringComparer.Ordinal);
        CancellationTokenSource? pending = null;
        bool visible = false;
        bool loading = false;
        int autoFillsSinceScroll = 0;
        double lastUserOffset = -1;

        double CurrentCardWidth()
        {
            var w = shelf.ActualWidth > 160 ? shelf.ActualWidth : 1120;
            return CoverLayoutHelper.ComputeShelfCardWidth(w, session.LockedAspect);
        }

        void ResizeCards()
        {
            var cw = CurrentCardWidth();
            foreach (var child in cardRow.Children)
            {
                if (child is Button btn && !ReferenceEquals(btn, tailHost))
                    btn.Width = cw;
            }
            var est = CoverLayoutHelper.EstimatedShelfHeight(cw, session.LockedAspect, isLive);
            if (Math.Abs(shelf.MinHeight - est) > 4) shelf.MinHeight = est;
        }

        void UpdateTail()
        {
            tailHost.Children.Clear();
            var c = ParkTheme.Current;
            var stack = new StackPanel
            {
                Spacing = 8,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            };

            if (loading)
            {
                stack.Children.Add(new ProgressRing { IsActive = true, Width = 24, Height = 24 });
            }
            else if (session.LastError is not null)
            {
                var verify = VerificationView.Action(session.LastError, v => LoadPageAsync(append: session.Items.Count > 0, manual: true, resume: v));
                stack.Children.Add(new TextBlock
                {
                    Text = verify is null ? L.Tr("加载失败") : L.Tr("站点验证暂未完成"),
                    FontSize = 11.5,
                    Foreground = c.OnSurfaceVariant,
                    TextWrapping = TextWrapping.Wrap,
                    TextAlignment = TextAlignment.Center,
                });
                stack.Children.Add(verify ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = LoadPageAsync(append: session.Items.Count > 0, manual: true)));
            }
            else if (session.HasNext)
            {
                stack.Children.Add(ParkKit.TonalButton(
                    L.Tr(session.AutoPaused ? "继续加载" : "加载更多"),
                    onClick: () =>
                    {
                        autoFillsSinceScroll = 0;
                        session.AutoPaused = false;
                        _ = LoadPageAsync(append: true, manual: true);
                    }));
            }
            else if (onEnterSite is not null)
            {
                stack.Children.Add(ParkKit.TonalButton(L.Tr("进入"), "\uE76C", onClick: onEnterSite));
            }

            tailHost.Children.Add(stack);
            tailHost.Visibility = stack.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        }

        void RenderFromSession(bool resetRow = false)
        {
            if (resetRow)
            {
                cardRow.Children.Clear();
                renderedUids.Clear();
            }

            var block = AppHost.Instance.CurrentBlockEngine;
            var visibleItems = session.Items.Where(w => !block.IsBlocked(w)).ToList();

            if (visibleItems.Count == 0)
            {
                shelf.Children.Clear();
                if (!session.Initialized && session.LastError is null)
                {
                    shelf.Children.Add(CoverLayoutHelper.BuildShelfSkeletonRow(shelf.ActualWidth, session.LockedAspect, isLive));
                }
                else if (session.LastError is not null)
                {
                    var verify = VerificationView.Action(session.LastError, v => LoadPageAsync(append: false, manual: true, resume: v));
                    var errRow = new StackPanel
                    {
                        Orientation = Orientation.Horizontal,
                        Spacing = 12,
                        VerticalAlignment = VerticalAlignment.Center,
                        Padding = new Thickness(4, 12, 4, 12),
                    };
                    errRow.Children.Add(new TextBlock
                    {
                        Text = verify is null ? L.Tr("加载失败") : L.Tr("站点验证暂未完成"),
                        Foreground = ParkTheme.Current.OnSurfaceVariant,
                        VerticalAlignment = VerticalAlignment.Center,
                    });
                    errRow.Children.Add(verify ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = LoadPageAsync(append: false, manual: true)));
                    shelf.Children.Add(errRow);
                }
                else
                {
                    var emptyRow = new StackPanel
                    {
                        Orientation = Orientation.Horizontal,
                        Spacing = 10,
                        VerticalAlignment = VerticalAlignment.Center,
                        Padding = new Thickness(4, 10, 4, 10),
                    };
                    emptyRow.Children.Add(new TextBlock
                    {
                        Text = L.Tr("没有结果"),
                        Foreground = ParkTheme.Current.OnSurfaceVariant,
                        VerticalAlignment = VerticalAlignment.Center,
                    });
                    if (session.HasNext)
                    {
                        emptyRow.Children.Add(ParkKit.TonalButton(L.Tr("继续加载"), onClick: () =>
                        {
                            session.AutoPaused = false;
                            _ = LoadPageAsync(append: true, manual: true);
                        }));
                    }
                    shelf.Children.Add(emptyRow);
                }
                return;
            }

            if (!shelf.Children.Contains(scroller))
            {
                shelf.Children.Clear();
                shelf.Children.Add(scroller);
            }

            if (cardRow.Children.Contains(tailHost))
                cardRow.Children.Remove(tailHost);

            var cw = CurrentCardWidth();
            foreach (var work in visibleItems)
            {
                if (!renderedUids.Add(work.Uid)) continue;
                var card = WorkCardBuilder.CreateCard(
                    work,
                    actions,
                    width: cw,
                    showSource: false,
                    bindTitle: titles.Bind,
                    aspectRatio: session.LockedAspect);
                cardRow.Children.Add(card);
            }

            cardRow.Children.Add(tailHost);
            UpdateTail();
            scroller.ResetNearEndGuard();
        }

        async Task LoadPageAsync(bool append, bool manual = false, SiteVerification? resume = null)
        {
            if (!shelf.IsLoaded || AppSettings.Instance.DataSavingMode || !AppSettings.Instance.ShowsHomeWorks(source)) return;
            if (!manual && !visible) return;
            if (loading) return;
            if (append && (!session.HasNext || (!manual && (session.AutoPaused || session.LastError is not null)))) return;

            pending?.Cancel();
            using var request = new CancellationTokenSource();
            pending = request;
            loading = true;
            session.LastError = null;

            if (!append)
            {
                session.Reset();
                RenderFromSession(resetRow: true);
            }
            else
            {
                UpdateTail();
            }

            try
            {
                await ShelfLoadGate.WaitAsync(request.Token);
                WorkPage page;
                try
                {
                    var reqPage = append ? session.NextPage : 1;
                    var reqCursor = append ? session.Cursor : null;
                    page = await AppHost.Instance.Sources.FetchFeedAsync(source, page: reqPage, cursor: reqCursor, ct: request.Token, resume: resume);
                }
                finally
                {
                    ShelfLoadGate.Release();
                }

                if (request.IsCancellationRequested || !shelf.IsLoaded) return;

                // Flatten BOTH page.Items and page.Sections, deduplicating by Uid (matching Android HomeFeed.kt)
                var incoming = new List<WorkItem>(page.Items.Count);
                foreach (var sec in page.Sections) incoming.AddRange(sec.Items);
                incoming.AddRange(page.Items);

                var fresh = new List<WorkItem>(incoming.Count);
                foreach (var w in incoming)
                {
                    if (!string.IsNullOrWhiteSpace(w.Id) && session.SeenUids.Add(w.Uid))
                        fresh.Add(w);
                }

                if (session.FirstBatchSize == 0 && fresh.Count > 0)
                {
                    session.FirstBatchSize = fresh.Count;
                    session.LockedAspect = CoverLayoutHelper.ComputeBatchAspect(fresh, manifest?.Type, manifest?.Category);
                }

                session.Items.AddRange(fresh);
                session.Initialized = true;
                session.NextPage = (append ? session.NextPage : 1) + 1;
                session.HasNext = page.HasNext;

                if (page.HasNext && !string.IsNullOrEmpty(page.Cursor))
                {
                    if (!session.SeenCursors.Add(page.Cursor))
                    {
                        session.HasNext = false;
                    }
                    else
                    {
                        session.Cursor = page.Cursor;
                    }
                }
                else
                {
                    session.Cursor = page.Cursor;
                }

                session.EmptyPages = fresh.Any(w => !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)) ? 0 : session.EmptyPages + 1;
                session.AutoPaused = session.EmptyPages >= 3;
                if (session.EmptyPages > 0 && !session.AutoPaused && session.HasNext)
                    shelf.DispatcherQueue.TryEnqueue(() => _ = LoadPageAsync(true));

                RenderFromSession(resetRow: !append);
            }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (Exception error)
            {
                if (!request.IsCancellationRequested)
                {
                    session.LastError = error;
                    session.Initialized = true;
                    RenderFromSession(resetRow: false);
                }
            }
            finally
            {
                loading = false;
                if (ReferenceEquals(pending, request)) pending = null;
                if (shelf.IsLoaded) UpdateTail();
            }
        }

        scroller.ScrollViewer.ViewChanged += (_, e) =>
        {
            if (Math.Abs(scroller.ScrollViewer.HorizontalOffset - lastUserOffset) > 40)
            {
                lastUserOffset = scroller.ScrollViewer.HorizontalOffset;
                autoFillsSinceScroll = 0;
            }
        };

        scroller.NearEndReached += () =>
        {
            if (!visible || loading || !session.HasNext || session.AutoPaused || session.LastError is not null) return;
            if (autoFillsSinceScroll >= 24) return;
            autoFillsSinceScroll++;
            _ = LoadPageAsync(append: true);
        };

        void Refresh()
        {
            session = GetOrCreateSession(source, defaultAspect);
            session.Reset();
            autoFillsSinceScroll = 0;
            if (visible) _ = LoadPageAsync(append: false, manual: true);
            else RenderFromSession(resetRow: true);
        }

        shelf.SizeChanged += (_, _) =>
        {
            if (renderedUids.Count > 0) ResizeCards();
            else if (!session.Initialized) RenderFromSession(resetRow: false);
        };

        shelf.EffectiveViewportChanged += (sender, e) =>
        {
            var rect = e.EffectiveViewport;
            visible = rect.Bottom > -160 && rect.Right > 0 && rect.Top < shelf.ActualHeight + 160 && rect.Left < shelf.ActualWidth;
            if (visible && !session.Initialized && !loading)
                _ = LoadPageAsync(append: false);
        };

        shelf.Loaded += (_, _) =>
        {
            reload.Add(Refresh);
            // Instant restore from in-memory session cache if already populated!
            RenderFromSession(resetRow: true);
            if (visible && !session.Initialized && !loading)
                _ = LoadPageAsync(append: false);
        };

        shelf.Unloaded += (_, _) =>
        {
            reload.Remove(Refresh);
            pending?.Cancel();
        };

        // Render initial cached content or aspect-matched skeleton immediately
        RenderFromSession(resetRow: true);
        return shelf;
    }
}
