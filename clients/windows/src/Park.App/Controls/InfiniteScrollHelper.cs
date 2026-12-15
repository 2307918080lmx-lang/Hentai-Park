using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace Park.App.Controls;

/// <summary>
/// Reusable scroll-triggered infinite pagination helper for both ScrollViewer and virtualized ListViewBase (GridView/ListView).
/// Features:
/// - Triggers load when within 360px of the bottom
/// - Automatically fills short viewports after page 1 (capped at MaxViewportAutoFills)
/// - Guards against consecutive empty filtered pages (pauses at MaxEmptyPages)
/// - Tracks seen cursors to prevent duplicate-cursor pagination loops
/// </summary>
public sealed class InfiniteScrollHelper
{
    public const double DefaultThreshold = 360.0;
    public const int MaxViewportAutoFills = 32;
    public const int MaxConsecutiveEmptyPages = 4;

    private readonly FrameworkElement _host;
    private readonly Func<bool> _canLoadMore;
    private readonly Func<Task> _loadMoreAsync;
    private readonly double _threshold;
    private readonly HashSet<string> _seenCursors = new(StringComparer.Ordinal);

    private ScrollViewer? _scrollViewer;
    private int _viewportAutoFills;
    private int _consecutiveEmptyPages;
    private bool _autoPaused;
    private bool _checking;

    public bool AutoPaused => _autoPaused;

    public InfiniteScrollHelper(
        FrameworkElement host,
        Func<bool> canLoadMore,
        Func<Task> loadMoreAsync,
        double threshold = DefaultThreshold)
    {
        _host = host;
        _canLoadMore = canLoadMore;
        _loadMoreAsync = loadMoreAsync;
        _threshold = threshold;

        _host.Loaded += OnLoaded;
        _host.Unloaded += OnUnloaded;
        if (_host.IsLoaded) Attach();
    }

    public void ResetSession()
    {
        _viewportAutoFills = 0;
        _consecutiveEmptyPages = 0;
        _autoPaused = false;
        _seenCursors.Clear();
    }

    public void ResumeFromManualTrigger()
    {
        _autoPaused = false;
        _consecutiveEmptyPages = 0;
        _viewportAutoFills = 0;
    }

    /// <summary>
    /// Validates whether a next-page cursor is fresh (not already visited).
    /// Returns false if a duplicate cursor loop is detected.
    /// </summary>
    public bool RegisterCursor(string? cursor)
    {
        if (string.IsNullOrEmpty(cursor)) return true;
        return _seenCursors.Add(cursor);
    }

    /// <summary>
    /// Call after each page finishes appending to update empty-page guard and
    /// trigger short-viewport auto-fill if content does not yet fill the viewport.
    /// </summary>
    public void NotifyPageLoaded(int visibleAddedCount)
    {
        if (visibleAddedCount == 0)
        {
            _consecutiveEmptyPages++;
            if (_consecutiveEmptyPages >= MaxConsecutiveEmptyPages)
            {
                _autoPaused = true;
                return;
            }
        }
        else
        {
            _consecutiveEmptyPages = 0;
        }

        if (!_host.IsLoaded) return;
        _host.DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
        {
            CheckTrigger(fromViewportFill: true);
        });
    }

    private void OnLoaded(object sender, RoutedEventArgs e) => Attach();

    private void OnUnloaded(object sender, RoutedEventArgs e) => Detach();

    private void Attach()
    {
        Detach();
        _scrollViewer = _host as ScrollViewer ?? FindScrollViewer(_host);
        if (_scrollViewer is null)
        {
            _host.DispatcherQueue.TryEnqueue(() =>
            {
                if (!_host.IsLoaded || _scrollViewer is not null) return;
                _scrollViewer = FindScrollViewer(_host);
                HookScrollViewer();
            });
            return;
        }
        HookScrollViewer();
    }

    private void HookScrollViewer()
    {
        if (_scrollViewer is null) return;
        _scrollViewer.ViewChanged += OnViewChanged;
        _scrollViewer.SizeChanged += OnSizeChanged;
        _host.DispatcherQueue.TryEnqueue(() => CheckTrigger(true));
    }

    private void Detach()
    {
        if (_scrollViewer is null) return;
        _scrollViewer.ViewChanged -= OnViewChanged;
        _scrollViewer.SizeChanged -= OnSizeChanged;
        _scrollViewer = null;
    }

    private void OnViewChanged(object? sender, ScrollViewerViewChangedEventArgs e)
    {
        if (_scrollViewer is not null && _scrollViewer.VerticalOffset > 24)
            _viewportAutoFills = 0;
        CheckTrigger(fromViewportFill: false);
    }

    private void OnSizeChanged(object sender, SizeChangedEventArgs e)
    {
        CheckTrigger(fromViewportFill: true);
    }

    public void CheckTrigger(bool fromViewportFill = false)
    {
        if (_checking || _autoPaused || !_host.IsLoaded || _scrollViewer is null) return;
        if (!_canLoadMore()) return;

        var sv = _scrollViewer;
        if (sv.ViewportHeight <= 0) return;

        var shortViewport = sv.ScrollableHeight <= sv.ViewportHeight * 0.25;
        var nearBottom = sv.VerticalOffset + sv.ViewportHeight >= sv.ExtentHeight - _threshold;

        if (!shortViewport && !nearBottom) return;
        if (fromViewportFill && shortViewport)
        {
            if (_viewportAutoFills >= MaxViewportAutoFills) return;
            _viewportAutoFills++;
        }

        _checking = true;
        _ = RunLoadAsync();
    }

    private async Task RunLoadAsync()
    {
        try
        {
            await _loadMoreAsync();
        }
        finally
        {
            _checking = false;
        }
    }

    public static ScrollViewer? FindScrollViewer(DependencyObject root)
    {
        if (root is ScrollViewer sv) return sv;
        var count = VisualTreeHelper.GetChildrenCount(root);
        for (var i = 0; i < count; i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            if (child is ScrollViewer direct) return direct;
            if (FindScrollViewer(child) is { } nested) return nested;
        }
        return null;
    }
}
