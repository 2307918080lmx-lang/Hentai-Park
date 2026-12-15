using Microsoft.UI.Composition.SystemBackdrops;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Interop;
using Park.App.Services;
using Park.App.Theme;
using Park.App.Views;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Park.Library;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage;
using Windows.System;

namespace Park.App.Shell;

public sealed class MainWindow : Window
{
    private const int MaxRetainedViewsPerTab = 12;

    private sealed record NavEntry(
        Func<FrameworkElement> Build,
        FrameworkElement? RetainedView,
        double VerticalOffset);

    private sealed class WorkspaceTab
    {
        public required string Id { get; init; }
        public required bool IsPrimary { get; init; }
        public required Border StageHost { get; init; }
        public string Title { get; set; } = string.Empty;
        public string Glyph { get; set; } = "\uE80F";
        public WorkItem? InitialWork { get; init; }
        public Func<FrameworkElement>? CurrentBuilder { get; set; }
        public List<NavEntry> BackStack { get; } = [];
        public Stack<NavEntry> ForwardStack { get; } = new();
    }

    private readonly WorkItem? _standaloneWork;
    private readonly FavoriteShelfView _shelf = new();
    internal DownloadStatus? DownloadFilter { get; set; }
    internal string? DownloadMediaFilter { get; set; }
    internal Stack<(long Time, string Key)> SubscriptionPages { get; } = new();
    private string _primarySectionTag = "discover";
    private bool _restoringNavigation;
    private readonly Microsoft.UI.System.ThemeSettings _systemTheme;

    private readonly List<WorkspaceTab> _tabs = [];
    private WorkspaceTab _activeTab = null!;

    private Grid _rootGrid = null!;
    private Grid _titleBarDragRegion = null!;
    private Button _backButton = null!;
    private Button _forwardButton = null!;
    private AutoSuggestBox _globalSearchBox = null!;
    private Border _incognitoPill = null!;
    private NavigationView _navView = null!;
    private Border _tabStripContainer = null!;
    private StackPanel _tabStripRow = null!;
    private Grid _tabsContentHost = null!;
    private Border _primaryStageHost = null!;
    private Border _toastHost = null!;
    private InfoBar? _activeToast;
    private DispatcherTimer? _toastTimer;
    private Grid _onboardingOverlay = null!;
    private Grid _lockOverlay = null!;
    private Grid _shutdownOverlay = null!;
    private Grid? _compactPlayer;
    private Border? _videoFrame;

    private static readonly HashSet<MainWindow> OpenWindows = [];
    private static long? _inactiveSince;
    private static DispatcherTimer? _lockTimer;
    private static bool _locked;
    private static bool _promptOnActivation;
    private static bool _unlockPromptOpen;
    private bool _active;
    internal bool IsActiveWindow => _active;
    // 原生 WebView2 是独立 HWND，应用锁和窗口关闭必须同步隐藏它。
    internal event Action? StopVerification;
    internal bool HasVerification => StopVerification != null;
    internal static MainWindow? OwnerOf(FrameworkElement element) =>
        OpenWindows.FirstOrDefault(window => window.Content.XamlRoot == element.XamlRoot);
    private bool _closing;
    private bool _allowClose;
    private bool _hiddenToTray;
    private bool _trayExitRequested;
    private WindowsTray? _tray;
    private DataTransferManager? _shareManager;
    private StorageFile? _shareFile;

    internal async Task ShareFileAsync(string path)
    {
        StorageFile file;
        try { file = await StorageFile.GetFileFromPathAsync(path); }
        catch (PathTooLongException)
        {
            // WinRT 可以逐级打开文件夹，完整下载路径可能超过直接查找的长度限制。
            var info = new FileInfo(path);
            var directory = info.Directory!;
            var folder = await StorageFolder.GetFolderFromPathAsync(directory.Root.FullName);
            foreach (var name in Path.GetRelativePath(directory.Root.FullName, directory.FullName)
                                     .Split(Path.DirectorySeparatorChar, StringSplitOptions.RemoveEmptyEntries))
                folder = await folder.GetFolderAsync(name);
            file = await folder.GetFileAsync(info.Name);
        }
        ShareFile(file);
    }

    internal void ShareFile(StorageFile file)
    {
        if (!OpenWindows.Contains(this)) return;
        ClearShareRequest();
        var hwnd = NativeWindowHelper.GetHwnd(this);
        _shareManager = DataTransferManagerInterop.GetForWindow(hwnd);
        _shareFile = file;
        _shareManager.DataRequested += SupplySharedFile;
        try { DataTransferManagerInterop.ShowShareUIForWindow(hwnd); }
        catch { ClearShareRequest(); throw; }
    }

    private void SupplySharedFile(DataTransferManager sender, DataRequestedEventArgs args)
    {
        if (_shareFile is not { } file) return;
        try
        {
            args.Request.Data.Properties.Title = file.Name;
            args.Request.Data.SetStorageItems([file], true);
        }
        finally { ClearShareRequest(); }
    }

    private void ClearShareRequest()
    {
        if (_shareManager is not null) _shareManager.DataRequested -= SupplySharedFile;
        _shareManager = null;
        _shareFile = null;
    }

    public MainWindow(WorkItem? standaloneWork = null)
    {
        _standaloneWork = standaloneWork;
        Title = "HentaiPark";

        _systemTheme = Microsoft.UI.System.ThemeSettings.CreateForWindowId(AppWindow.Id);
        ParkTheme.HighContrast = _systemTheme.HighContrast;
        ParkTheme.Refresh();
        ApplyBackdrop();

        var hwnd = NativeWindowHelper.GetHwnd(this);
        if (AppHost.Instance.Sources.HostWindowHandle == 0)
        {
            AppHost.Instance.Sources.HostWindowHandle = hwnd;
        }

        NativeWindowHelper.ResizeWindow(this, standaloneWork is null ? 1440 : 1180, standaloneWork is null ? 900 : 840);

        if (OpenWindows.Count == 0) _promptOnActivation = _locked = AppSettings.Instance.AppLock;
        BuildShellLayout();
        ApplySecurityAndTheme();
        OpenWindows.Add(this);

        AppSettings.Instance.Changed += OnSettingsChanged;
        L.LocaleChanged += RefreshShellLocale;
        _systemTheme.Changed += OnContrastChanged;
        Activated += OnWindowActivated;

        var appWindow = NativeWindowHelper.GetAppWindow(this);
        appWindow.SetIcon(Path.Combine(AppContext.BaseDirectory, "Branding", "app.ico"));
        appWindow.Changed += (_, change) =>
        {
            if (change.DidPresenterChange && appWindow.Presenter.Kind != AppWindowPresenterKind.CompactOverlay)
                RestorePlayerLayout();
        };
        appWindow.Closing += OnAppWindowClosing;
        Closed += (_, _) =>
        {
            _tray?.Dispose();
            _tray = null;
            _toastTimer?.Stop();
            ClearShareRequest();
            OpenWindows.Remove(this);
            AppSettings.Instance.Changed -= OnSettingsChanged;
            L.LocaleChanged -= RefreshShellLocale;
            _systemTheme.Changed -= OnContrastChanged;
            if (OpenWindows.Count == 0) StopLockTimer();
        };
    }

    private FrameworkElement? CurrentActiveView => _activeTab?.StageHost.Child as FrameworkElement;

    private WorkNavigationCallbacks CreateCallbacks() => new(
        OpenWork: (work, backgroundTab) =>
        {
            if (backgroundTab)
            {
                OpenWorkInTab(work, selectImmediately: false);
            }
            else
            {
                OpenWork(work, returnView: CurrentActiveView);
            }
        },
        OpenInNewWindow: work =>
        {
            var win = new MainWindow(standaloneWork: work);
            win.Activate();
        },
        SearchTagInSource: (sourceKey, keyword, filters) =>
        {
            OpenSource(sourceKey, keyword, filters, returnView: CurrentActiveView);
        });

    private void BuildShellLayout()
    {
        var c = ParkTheme.Current;
        _rootGrid = new Grid
        {
            Background = c.Surface,
            FlowDirection = L.IsRtl ? FlowDirection.RightToLeft : FlowDirection.LeftToRight,
        };
        _rootGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(46) });
        _rootGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        // Global Ctrl+K, Alt+Left, Alt+Right, Ctrl+W keyboard accelerators
        var ctrlK = new KeyboardAccelerator { Key = VirtualKey.K, Modifiers = VirtualKeyModifiers.Control };
        ctrlK.Invoked += (_, e) =>
        {
            e.Handled = true;
            if (!IsGated) _globalSearchBox.Focus(FocusState.Programmatic);
        };
        _rootGrid.KeyboardAccelerators.Add(ctrlK);

        var altLeft = new KeyboardAccelerator { Key = VirtualKey.Left, Modifiers = VirtualKeyModifiers.Menu };
        altLeft.Invoked += (_, e) =>
        {
            if (!IsGated && _activeTab.BackStack.Count > 0)
            {
                e.Handled = true;
                NavigateBack();
            }
        };
        _rootGrid.KeyboardAccelerators.Add(altLeft);

        var altRight = new KeyboardAccelerator { Key = VirtualKey.Right, Modifiers = VirtualKeyModifiers.Menu };
        altRight.Invoked += (_, e) =>
        {
            if (!IsGated && _activeTab.ForwardStack.Count > 0)
            {
                e.Handled = true;
                NavigateForward();
            }
        };
        _rootGrid.KeyboardAccelerators.Add(altRight);

        var ctrlW = new KeyboardAccelerator { Key = VirtualKey.W, Modifiers = VirtualKeyModifiers.Control };
        ctrlW.Invoked += (_, e) =>
        {
            if (!IsGated && !_activeTab.IsPrimary)
            {
                e.Handled = true;
                CloseTab(_activeTab);
            }
        };
        _rootGrid.KeyboardAccelerators.Add(ctrlW);

        // Mouse back/forward side buttons (XButton1 / XButton2) per WINDOWS.md
        _rootGrid.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, e) =>
        {
            if (IsGated || e.Handled) return;
            var props = e.GetCurrentPoint(_rootGrid).Properties;
            if (props.IsXButton1Pressed && _activeTab.BackStack.Count > 0)
            {
                e.Handled = true;
                NavigateBack();
            }
            else if (props.IsXButton2Pressed && _activeTab.ForwardStack.Count > 0)
            {
                e.Handled = true;
                NavigateForward();
            }
        }), handledEventsToo: false);

        // 1. Custom 46epx Immersive TitleBar
        var titleBar = BuildTitleBar(c);
        Grid.SetRow(titleBar, 0);
        _rootGrid.Children.Add(titleBar);

        // 2. Adaptive Workspace Body
        if (_standaloneWork is not null)
        {
            _primaryStageHost = new Border
            {
                Background = c.Workspace,
                Padding = new Thickness(0),
            };
            var primaryTab = new WorkspaceTab
            {
                Id = "primary",
                IsPrimary = true,
                Title = L.Tr("工作区"),
                StageHost = _primaryStageHost,
            };
            _tabs.Add(primaryTab);
            _activeTab = primaryTab;

            Grid.SetRow(_primaryStageHost, 1);
            _rootGrid.Children.Add(_primaryStageHost);
        }
        else
        {
            _navView = BuildNavigationView(c);
            Grid.SetRow(_navView, 1);
            _rootGrid.Children.Add(_navView);
        }

        // Non-blocking Toast / InfoBar host (above workspace, below lock/onboarding overlays)
        _toastHost = new Border
        {
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Bottom,
            Margin = new Thickness(24, 0, 24, 24),
            MaxWidth = 520,
            Visibility = Visibility.Collapsed,
        };
        Grid.SetRow(_toastHost, 1);
        _rootGrid.Children.Add(_toastHost);

        // Overlays: Onboarding (18+ gate), AppLock (Windows Hello), Graceful Shutdown
        _onboardingOverlay = BuildOnboardingOverlay(c);
        Grid.SetRowSpan(_onboardingOverlay, 2);
        _rootGrid.Children.Add(_onboardingOverlay);

        _lockOverlay = BuildLockOverlay(c);
        Grid.SetRowSpan(_lockOverlay, 2);
        _rootGrid.Children.Add(_lockOverlay);

        _shutdownOverlay = BuildShutdownOverlay(c);
        Grid.SetRowSpan(_shutdownOverlay, 2);
        _rootGrid.Children.Add(_shutdownOverlay);

        Content = _rootGrid;
        NativeWindowHelper.ConfigureCustomTitleBar(this, _titleBarDragRegion, c.IsDark);

        RefreshOverlaysVisibility();
        if (_standaloneWork is null) SelectPrimarySection("discover", domainFilter: null);
        else NavigatePrimary(() => WorkDetailAndReadersViews.CreateWorkDetailView(_standaloneWork, this, CreateCallbacks()), recordHistory: false);
    }

    internal void ShowToast(
        string message,
        string? actionLabel = null,
        Action? action = null,
        InfoBarSeverity severity = InfoBarSeverity.Informational,
        int durationMs = 4200)
    {
        if (string.IsNullOrWhiteSpace(message)) return;
        DispatcherQueue.TryEnqueue(() =>
        {
            if (_closing || _toastHost is null) return;
            _toastTimer?.Stop();

            var c = ParkTheme.Current;
            var bar = new InfoBar
            {
                Message = message,
                Severity = severity,
                IsOpen = true,
                IsClosable = true,
                Background = ParkKit.AcrylicSurfaceBrush(),
                BorderBrush = c.OutlineVariant,
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(10),
            };
            if (!string.IsNullOrWhiteSpace(actionLabel) && action is not null)
            {
                var btn = ParkKit.TonalButton(actionLabel, onClick: () =>
                {
                    bar.IsOpen = false;
                    _toastHost.Visibility = Visibility.Collapsed;
                    action();
                });
                btn.MinHeight = 28;
                btn.Padding = new Thickness(10, 3, 10, 3);
                bar.ActionButton = btn;
            }
            bar.CloseButtonClick += (_, _) =>
            {
                _toastTimer?.Stop();
                _toastHost.Visibility = Visibility.Collapsed;
            };

            _activeToast = bar;
            _toastHost.Child = bar;
            _toastHost.Visibility = Visibility.Visible;
            ParkKit.FadeIn(_toastHost, 120);

            if (_toastTimer is null)
            {
                _toastTimer = new DispatcherTimer();
                _toastTimer.Tick += (_, _) =>
                {
                    _toastTimer.Stop();
                    if (_activeToast is not null) _activeToast.IsOpen = false;
                    _toastHost.Visibility = Visibility.Collapsed;
                };
            }
            _toastTimer.Interval = TimeSpan.FromMilliseconds(durationMs);
            _toastTimer.Start();
        });
    }

    private Grid BuildTitleBar(ParkBrushScheme c)
    {
        var bar = new Grid
        {
            Height = 46,
            Padding = new Thickness(8, 0, 142, 0),
            ColumnSpacing = 8,
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
        };
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto }); // nav buttons
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto }); // brand
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) }); // fluid search/tools
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto }); // incognito pill

        var navBtns = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
        _backButton = new Button
        {
            Content = new FontIcon { Glyph = "\uE72B", FontSize = 14 },
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
            BorderThickness = new Thickness(0),
            Width = 32,
            Height = 32,
            CornerRadius = new CornerRadius(6),
            IsEnabled = false,
            Opacity = 0.4,
        };
        ToolTipService.SetToolTip(_backButton, L.Tr("返回"));
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(_backButton, L.Tr("返回"));
        _backButton.Click += (_, _) => NavigateBack();
        navBtns.Children.Add(_backButton);

        _forwardButton = new Button
        {
            Content = new FontIcon { Glyph = "\uE72A", FontSize = 14 },
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
            BorderThickness = new Thickness(0),
            Width = 32,
            Height = 32,
            CornerRadius = new CornerRadius(6),
            IsEnabled = false,
            Opacity = 0.4,
            Visibility = Visibility.Collapsed,
        };
        _forwardButton.Click += (_, _) => NavigateForward();
        navBtns.Children.Add(_forwardButton);

        Grid.SetColumn(navBtns, 0);
        bar.Children.Add(navBtns);

        var brandRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, VerticalAlignment = VerticalAlignment.Center };
        brandRow.Children.Add(new Border
        {
            Width = 22,
            Height = 22,
            CornerRadius = new CornerRadius(6),
            Background = c.Primary,
            Child = new TextBlock
            {
                Text = "P",
                FontFamily = ParkTheme.SerifFont,
                FontSize = 13,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Foreground = c.OnPrimary,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            },
        });
        var brandTitle = new TextBlock
        {
            Text = "HentaiPark",
            FontFamily = ParkTheme.SerifFont,
            FontSize = 15,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            Foreground = c.OnSurface,
            VerticalAlignment = VerticalAlignment.Center,
        };
        brandRow.Children.Add(brandTitle);
        Grid.SetColumn(brandRow, 1);
        bar.Children.Add(brandRow);

        _titleBarDragRegion = bar;

        _globalSearchBox = new AutoSuggestBox
        {
            MinWidth = 120,
            MaxWidth = 400,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            PlaceholderText = L.Tr("全局搜索、粘贴链接或输入番号 (Ctrl+K)"),
            QueryIcon = new SymbolIcon(Symbol.Find),
            VerticalAlignment = VerticalAlignment.Center,
        };
        _globalSearchBox.QuerySubmitted += (_, args) =>
        {
            var q = args.QueryText?.Trim() ?? string.Empty;
            if (string.IsNullOrEmpty(q)) { SearchAcrossSources("", returnView: CurrentActiveView); return; }

            var direct = AppHost.Instance.Sources.TryResolveDirectInput(q);
            if (direct is var (srcRec, workId))
            {
                var stub = new WorkItem(srcRec.Key, workId, workId, string.Empty, string.Empty, false, null, null, null, null, null, string.Empty, srcRec.Manifest.Category, string.Empty, null, string.Empty, string.Empty, srcRec.Manifest.Type, null, [], [], null, []);
                OpenWork(stub, returnView: CurrentActiveView);
                return;
            }

            SearchAcrossSources(q, remember: true, returnView: CurrentActiveView);
        };
        var searchContainer = new Grid
        {
            HorizontalAlignment = HorizontalAlignment.Stretch,
            VerticalAlignment = VerticalAlignment.Center,
            Margin = new Thickness(8, 0, 8, 0),
        };
        searchContainer.Children.Add(_globalSearchBox);
        Grid.SetColumn(searchContainer, 2);
        bar.Children.Add(searchContainer);

        // Incognito status capsule in titlebar (non-layout-shifting!)
        _incognitoPill = new Border
        {
            Background = c.SecondaryContainer,
            CornerRadius = new CornerRadius(14),
            Padding = new Thickness(10, 4, 10, 4),
            VerticalAlignment = VerticalAlignment.Center,
            Visibility = AppSettings.Instance.Incognito ? Visibility.Visible : Visibility.Collapsed,
            Child = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                Spacing = 6,
                Children =
                {
                    new FontIcon { Glyph = "\uED1A", FontSize = 13, Foreground = c.OnSecondaryContainer },
                    new TextBlock
                    {
                        Text = L.Tr("无痕浏览"),
                        FontSize = 12,
                        FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                        Foreground = c.OnSecondaryContainer,
                    },
                },
            },
        };
        _incognitoPill.PointerPressed += (_, _) => AppSettings.Instance.Incognito = false;
        Grid.SetColumn(_incognitoPill, 3);
        bar.Children.Add(_incognitoPill);

        // The whole row is caption space except for the interactive controls.
        void UpdateHitRegions()
        {
            if (bar.XamlRoot is null || !bar.IsLoaded || _titleBarDragRegion != bar) return;
            brandTitle.Visibility = bar.ActualWidth < 680 ? Visibility.Collapsed : Visibility.Visible;
            var scale = bar.XamlRoot.RasterizationScale;
            var regions = new List<Windows.Graphics.RectInt32>();
            foreach (FrameworkElement control in new FrameworkElement[] { _backButton, _forwardButton, _globalSearchBox, _incognitoPill })
            {
                if (control.Visibility != Visibility.Visible || control.ActualWidth <= 0) continue;
                var origin = control.TransformToVisual(null).TransformPoint(new Windows.Foundation.Point());
                var left = (int)Math.Floor(origin.X * scale);
                var top = (int)Math.Floor(origin.Y * scale);
                regions.Add(new Windows.Graphics.RectInt32(left, top,
                    (int)Math.Ceiling((origin.X + control.ActualWidth) * scale) - left,
                    (int)Math.Ceiling((origin.Y + control.ActualHeight) * scale) - top));
            }
            Microsoft.UI.Input.InputNonClientPointerSource.GetForWindowId(AppWindow.Id)
                .SetRegionRects(Microsoft.UI.Input.NonClientRegionKind.Passthrough, regions.ToArray());
        }
        void RootChanged(XamlRoot sender, XamlRootChangedEventArgs args) => UpdateHitRegions();
        XamlRoot? attachedRoot = null;
        bar.Loaded += (_, _) =>
        {
            attachedRoot = bar.XamlRoot;
            attachedRoot.Changed += RootChanged;
            UpdateHitRegions();
        };
        bar.Unloaded += (_, _) =>
        {
            if (attachedRoot != null) attachedRoot.Changed -= RootChanged;
        };
        bar.SizeChanged += (_, _) => UpdateHitRegions();
        _globalSearchBox.SizeChanged += (_, _) => UpdateHitRegions();

        return bar;
    }

    private NavigationView BuildNavigationView(ParkBrushScheme c)
    {
        var nav = new NavigationView
        {
            IsBackButtonVisible = NavigationViewBackButtonVisible.Collapsed,
            IsSettingsVisible = false,
            PaneDisplayMode = NavigationViewPaneDisplayMode.Auto,
            CompactModeThresholdWidth = 0,
            ExpandedModeThresholdWidth = 840,
            OpenPaneLength = 224,
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
        };

        PopulateNavigation(nav);

        void OpenSection(NavigationViewItem? item, bool reenter)
        {
            if (_restoringNavigation || item?.Tag is not string tag) return;
            var primary = _tabs[0];
            if (tag == _primarySectionTag && (!reenter || (primary.BackStack.Count == 0 && _activeTab == primary))) return;
            if (tag.StartsWith("domain:", StringComparison.Ordinal))
            {
                SelectPrimarySection("discover", tag[7..]);
            }
            else
            {
                SelectPrimarySection(tag, null);
            }
        }
        nav.SelectionChanged += (_, args) => OpenSection(args.SelectedItemContainer as NavigationViewItem, false);
        nav.ItemInvoked += (_, args) => OpenSection(args.InvokedItemContainer as NavigationViewItem, true);

        // Multi-tab workspace: auto-hides the 38px tab strip when only 1 tab is open,
        // and keeps each tab's StageHost permanently mounted (Visibility toggled, zero spurious Unloaded).
        var workspaceRoot = new Grid { Background = c.Workspace };
        workspaceRoot.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        workspaceRoot.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        _tabStripRow = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 4,
            Padding = new Thickness(12, 6, 12, 6),
        };
        var tabStripScroll = new HorizontalShelfScroller(allowPlainWheelHorizontal: true)
        {
            ShelfContent = _tabStripRow,
        };
        _tabStripContainer = new Border
        {
            Background = c.Surface,
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(0, 0, 0, 1),
            Child = tabStripScroll,
            Visibility = Visibility.Collapsed,
        };
        Grid.SetRow(_tabStripContainer, 0);
        workspaceRoot.Children.Add(_tabStripContainer);

        _tabsContentHost = new Grid
        {
            Background = c.Workspace,
            CornerRadius = new CornerRadius(12, 0, 0, 0),
        };
        Grid.SetRow(_tabsContentHost, 1);
        workspaceRoot.Children.Add(_tabsContentHost);

        _primaryStageHost = new Border
        {
            Background = c.Workspace,
            CornerRadius = new CornerRadius(12, 0, 0, 0),
        };
        var primaryTab = new WorkspaceTab
        {
            Id = "primary",
            IsPrimary = true,
            Title = L.Tr("工作区"),
            Glyph = "\uE80F",
            StageHost = _primaryStageHost,
        };
        _tabs.Add(primaryTab);
        _activeTab = primaryTab;
        _tabsContentHost.Children.Add(_primaryStageHost);
        RebuildTabStrip();

        nav.Content = workspaceRoot;
        return nav;
    }

    private void RebuildTabStrip()
    {
        if (_tabStripContainer is null || _tabStripRow is null) return;
        _tabStripContainer.Visibility = _tabs.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
        _tabStripRow.Children.Clear();
        if (_tabs.Count <= 1) return;

        var c = ParkTheme.Current;
        foreach (var tab in _tabs)
        {
            var captured = tab;
            var isSelected = ReferenceEquals(tab, _activeTab);
            var fg = isSelected ? c.OnSecondaryContainer : c.OnSurfaceVariant;

            var inner = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6, VerticalAlignment = VerticalAlignment.Center };
            inner.Children.Add(new FontIcon { Glyph = tab.Glyph, FontSize = 12, Foreground = fg });
            inner.Children.Add(new TextBlock
            {
                Text = tab.Title.Length > 26 ? tab.Title[..26] + "…" : tab.Title,
                FontFamily = ParkTheme.SansFont,
                FontSize = 12.5,
                FontWeight = isSelected ? Microsoft.UI.Text.FontWeights.SemiBold : Microsoft.UI.Text.FontWeights.Normal,
                Foreground = fg,
                VerticalAlignment = VerticalAlignment.Center,
            });

            if (!tab.IsPrimary)
            {
                var closeBtn = new Button
                {
                    Content = new FontIcon { Glyph = "\uE711", FontSize = 10, Foreground = fg },
                    Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
                    BorderThickness = new Thickness(0),
                    Padding = new Thickness(3),
                    MinWidth = 20,
                    MinHeight = 20,
                    CornerRadius = new CornerRadius(4),
                };
                ToolTipService.SetToolTip(closeBtn, L.Tr("关闭"));
                closeBtn.Click += (_, _) => CloseTab(captured);
                inner.Children.Add(closeBtn);
            }

            var tabBtn = new Button
            {
                Content = inner,
                Background = isSelected ? c.SecondaryContainer : c.ContainerHigh,
                Foreground = fg,
                BorderBrush = isSelected ? c.OutlineVariant : new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0)),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(8),
                Padding = new Thickness(10, 4, tab.IsPrimary ? 10 : 6, 4),
                MinHeight = 30,
            };
            tabBtn.Resources["ButtonBackgroundPointerOver"] = isSelected ? c.SecondaryContainerPointerOver : c.ContainerHighestPointerOver;
            tabBtn.Resources["ButtonBackgroundPressed"] = isSelected ? c.SecondaryContainerPressed : c.ContainerHighestPressed;
            tabBtn.Resources["ButtonForegroundPointerOver"] = fg;
            tabBtn.Resources["ButtonForegroundPressed"] = fg;
            ToolTipService.SetToolTip(tabBtn, tab.Title);

            tabBtn.Click += (_, _) => SwitchToTab(captured);
            if (!tab.IsPrimary)
            {
                tabBtn.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, e) =>
                {
                    if (!e.GetCurrentPoint(tabBtn).Properties.IsMiddleButtonPressed) return;
                    e.Handled = true;
                    CloseTab(captured);
                }), handledEventsToo: true);
            }

            _tabStripRow.Children.Add(tabBtn);
        }
    }

    private void SwitchToTab(WorkspaceTab tab)
    {
        if (ReferenceEquals(_activeTab, tab) || !_tabs.Contains(tab)) return;
        StopVerification?.Invoke();
        _activeTab.StageHost.Visibility = Visibility.Collapsed;
        _activeTab = tab;
        _activeTab.StageHost.Visibility = Visibility.Visible;
        RebuildTabStrip();
        UpdateBackButtonState();
    }

    private void CloseTab(WorkspaceTab tab)
    {
        if (tab.IsPrimary) return;
        var index = _tabs.IndexOf(tab);
        if (index < 0) return;
        if (ReferenceEquals(_activeTab, tab))
        {
            var next = _tabs[Math.Max(0, index - 1)];
            SwitchToTab(next);
        }
        tab.StageHost.Child = null;
        tab.BackStack.Clear();
        tab.ForwardStack.Clear();
        _tabs.Remove(tab);
        _tabsContentHost?.Children.Remove(tab.StageHost);
        RebuildTabStrip();
        UpdateBackButtonState();
    }

    private static void PopulateNavigation(NavigationView nav)
    {
        var discoverItem = new NavigationViewItem
        {
            Content = L.Tr("发现"),
            Tag = "discover",
            Icon = new FontIcon { Glyph = "\uE805" },
            SelectsOnInvoked = true,
        };

        foreach (var domainKey in AppSettings.Instance.DomainOrder)
        {
            discoverItem.MenuItems.Add(new NavigationViewItem
            {
                Content = L.DomainDisplayName(domainKey),
                Tag = $"domain:{domainKey}",
                Icon = new FontIcon { Glyph = "\uE8B7", FontSize = 13 },
            });
        }

        nav.MenuItems.Add(discoverItem);
        nav.MenuItems.Add(new NavigationViewItem
        {
            Content = L.Tr("收藏"),
            Tag = "library",
            Icon = new FontIcon { Glyph = "\uE8F1" },
        });
        nav.MenuItems.Add(new NavigationViewItem
        {
            Content = L.Tr("下载"),
            Tag = "downloads",
            Icon = new FontIcon { Glyph = "\uE896" },
        });
        nav.MenuItems.Add(new NavigationViewItem
        {
            Content = L.Tr("订阅"),
            Tag = "subscriptions",
            Icon = new FontIcon { Glyph = "\uE787" },
        });

        nav.FooterMenuItems.Add(new NavigationViewItem
        {
            Content = L.Tr("站点管理"),
            Tag = "sources",
            Icon = new FontIcon { Glyph = "\uE774" },
        });
        nav.FooterMenuItems.Add(new NavigationViewItem
        {
            Content = L.Tr("设置"),
            Tag = "settings",
            Icon = new FontIcon { Glyph = "\uE713" },
        });
    }

    internal void SearchAcrossSources(string keyword, string? category = null, bool metadataOnly = false, bool remember = false, FrameworkElement? returnView = null)
    {
        var results = DiscoverAndSearchViews.CreateAggregateSearchView(keyword, CreateCallbacks(), this, category, metadataOnly, remember);
        NavigateInActiveTab(() => results, recordHistory: true, returnView: returnView ?? CurrentActiveView);
    }

    public void OpenWorkInTab(WorkItem work, bool selectImmediately)
    {
        if (_tabsContentHost is null)
        {
            OpenWork(work, returnView: CurrentActiveView);
            return;
        }

        var host = new Border
        {
            Background = ParkTheme.Current.Workspace,
            CornerRadius = new CornerRadius(12, 0, 0, 0),
            Visibility = Visibility.Collapsed,
        };
        Func<FrameworkElement> builder = () => WorkDetailAndReadersViews.CreateWorkDetailView(work, this, CreateCallbacks());
        var tab = new WorkspaceTab
        {
            Id = Guid.NewGuid().ToString("N"),
            IsPrimary = false,
            Title = string.IsNullOrWhiteSpace(work.Title) ? work.Id : work.Title,
            Glyph = ParkKit.MediaSemanticGlyph(work.MediaKind),
            InitialWork = work,
            StageHost = host,
            CurrentBuilder = builder,
        };
        host.Child = builder();
        _tabs.Add(tab);
        _tabsContentHost.Children.Add(host);

        if (selectImmediately)
            SwitchToTab(tab);
        else
            RebuildTabStrip();
    }

    internal void OpenWork(WorkItem work, FrameworkElement? returnView = null) =>
        NavigateInActiveTab(() => WorkDetailAndReadersViews.CreateWorkDetailView(work, this, CreateCallbacks()), recordHistory: true, returnView: returnView ?? CurrentActiveView);

    internal void OpenSource(string source, string? keyword = null, System.Text.Json.Nodes.JsonObject? filters = null,
        string? link = null, WorkPage? initialPage = null, string? category = null, FrameworkElement? returnView = null,
        bool focusSearch = false)
    {
        var list = DiscoverAndSearchViews.CreateSourceBrowseView(source, keyword, CreateCallbacks(), this, filters, link, initialPage, category, focusSearch);
        NavigateInActiveTab(() => list, recordHistory: true, returnView: returnView ?? CurrentActiveView);
    }

    public void NavigatePrimary(Func<FrameworkElement> pageBuilder, bool recordHistory = true) =>
        NavigateInActiveTab(pageBuilder, recordHistory, CurrentActiveView);

    internal void NavigatePrimary(Func<FrameworkElement> pageBuilder, bool recordHistory, FrameworkElement? returnView) =>
        NavigateInActiveTab(pageBuilder, recordHistory, returnView ?? CurrentActiveView);

    private void NavigateInActiveTab(Func<FrameworkElement> pageBuilder, bool recordHistory, FrameworkElement? returnView, WorkspaceTab? targetTab = null)
    {
        var tab = targetTab ?? _activeTab;
        if (!ReferenceEquals(tab, _activeTab))
            SwitchToTab(tab);

        if (recordHistory && tab.CurrentBuilder is not null)
        {
            var currentView = tab.StageHost.Child as FrameworkElement;
            var offset = CaptureScrollOffset(currentView);
            // Retain live browse/discover/detail/library views for instant Back with exact scroll restoration,
            // while NEVER retaining ReaderSurface so media/audio/display handles always release on navigation.
            var canRetain = currentView is not null && currentView is not ReaderSurface &&
                            (returnView is null || ReferenceEquals(currentView, returnView));
            tab.BackStack.Add(new NavEntry(tab.CurrentBuilder, canRetain ? currentView : null, offset));
            TrimRetainedViews(tab.BackStack);
            tab.ForwardStack.Clear();
        }

        tab.CurrentBuilder = pageBuilder;
        var nextView = pageBuilder();
        tab.StageHost.Child = nextView;
        if (recordHistory) ParkKit.FadeIn(nextView, 150);
        UpdateBackButtonState();
    }

    private static void TrimRetainedViews(List<NavEntry> stack)
    {
        var retained = 0;
        for (var i = stack.Count - 1; i >= 0; i--)
        {
            if (stack[i].RetainedView is null) continue;
            retained++;
            if (retained > MaxRetainedViewsPerTab)
                stack[i] = stack[i] with { RetainedView = null };
        }
    }

    private static double CaptureScrollOffset(FrameworkElement? view)
    {
        if (view is null) return 0;
        var sv = InfiniteScrollHelper.FindScrollViewer(view);
        return sv?.VerticalOffset ?? 0;
    }

    private static void RestoreScrollOffset(FrameworkElement view, double offset)
    {
        if (offset <= 0.5) return;
        void Apply()
        {
            var sv = InfiniteScrollHelper.FindScrollViewer(view);
            sv?.ChangeView(null, offset, null, disableAnimation: true);
        }
        if (view.IsLoaded) view.DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, Apply);
        else
        {
            void Once(object sender, RoutedEventArgs args)
            {
                view.Loaded -= Once;
                view.DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, Apply);
            }
            view.Loaded += Once;
        }
    }

    internal void OpenSubscriptionSettings() =>
        NavigateInActiveTab(() => LibraryAndSettingsViews.CreateSubscriptionsView(this, CreateCallbacks(),
            LibraryAndSettingsViews.SubscriptionSection.Targets), recordHistory: true, returnView: CurrentActiveView);

    public void NavigateBackFromView() => NavigateBack();

    private void NavigateBack()
    {
        var tab = _activeTab;
        if (tab.BackStack.Count == 0) return;

        var currentView = tab.StageHost.Child as FrameworkElement;
        if (tab.CurrentBuilder is not null)
        {
            var canRetain = currentView is not null && currentView is not ReaderSurface;
            tab.ForwardStack.Push(new NavEntry(tab.CurrentBuilder, canRetain ? currentView : null, CaptureScrollOffset(currentView)));
        }

        var prev = tab.BackStack[^1];
        tab.BackStack.RemoveAt(tab.BackStack.Count - 1);
        tab.CurrentBuilder = prev.Build;
        var view = prev.RetainedView ?? prev.Build();
        tab.StageHost.Child = view;
        RestoreScrollOffset(view, prev.VerticalOffset);
        UpdateBackButtonState();
    }

    private void NavigateForward()
    {
        var tab = _activeTab;
        if (tab.ForwardStack.Count == 0) return;

        var currentView = tab.StageHost.Child as FrameworkElement;
        if (tab.CurrentBuilder is not null)
        {
            var canRetain = currentView is not null && currentView is not ReaderSurface;
            tab.BackStack.Add(new NavEntry(tab.CurrentBuilder, canRetain ? currentView : null, CaptureScrollOffset(currentView)));
            TrimRetainedViews(tab.BackStack);
        }

        var next = tab.ForwardStack.Pop();
        tab.CurrentBuilder = next.Build;
        var view = next.RetainedView ?? next.Build();
        tab.StageHost.Child = view;
        RestoreScrollOffset(view, next.VerticalOffset);
        UpdateBackButtonState();
    }

    private void UpdateBackButtonState()
    {
        if (_backButton is null || _activeTab is null) return;
        var canBack = _activeTab.BackStack.Count > 0;
        var canForward = _activeTab.ForwardStack.Count > 0;
        _backButton.IsEnabled = canBack;
        _backButton.Opacity = canBack ? 1.0 : 0.4;
        if (_forwardButton is not null)
        {
            _forwardButton.Visibility = canForward ? Visibility.Visible : Visibility.Collapsed;
            _forwardButton.IsEnabled = canForward;
            _forwardButton.Opacity = canForward ? 1.0 : 0.4;
        }
    }

    private Func<FrameworkElement> BuildDiscoverBuilder(string? domainFilter)
    {
        void OpenHistory(HistoryDomainScope? scope)
        {
            var history = new FavoriteShelfView(showHistory: true, historyScope: scope);
            NavigateInActiveTab(() => history.Create(CreateCallbacks(), this), recordHistory: true, returnView: CurrentActiveView);
        }

        return () => DiscoverAndSearchViews.CreateDiscoverView(
            domainFilter,
            CreateCallbacks(),
            onSelectDomain: OpenDiscoverDomain,
            onOpenSource: (src, category) => OpenSource(src.Key, category: category, returnView: CurrentActiveView),
            onOpenRankings: () => NavigateInActiveTab(() => DiscoverAndSearchViews.CreateRankingsView(CreateCallbacks(), this, domainFilter), recordHistory: true, returnView: CurrentActiveView),
            onOpenReverseSearch: () => NavigateInActiveTab(() => DiscoverAndSearchViews.CreateReverseSearchView(this), recordHistory: true, returnView: CurrentActiveView),
            onOpenHistory: OpenHistory,
            onReferenceSearch: (keyword, category) => SearchAcrossSources(keyword, category, metadataOnly: true, returnView: CurrentActiveView),
            onDomainSearch: (keyword, category) => SearchAcrossSources(keyword, category, remember: true, returnView: CurrentActiveView),
            onSearchSource: src => OpenSource(src.Key, returnView: CurrentActiveView, focusSearch: true));
    }

    private void OpenDiscoverDomain(string? domainFilter)
    {
        // Clicking a domain capsule on Discover preserves Back history instead of wiping it.
        _primarySectionTag = domainFilter is null ? "discover" : "domain:" + domainFilter;
        NavigateInActiveTab(BuildDiscoverBuilder(domainFilter), recordHistory: true, returnView: CurrentActiveView);
    }

    private void SelectPrimarySection(string section, string? domainFilter)
    {
        var primary = _tabs[0];
        if (!ReferenceEquals(_activeTab, primary)) SwitchToTab(primary);
        _primarySectionTag = domainFilter is null ? section : "domain:" + domainFilter;
        primary.BackStack.Clear();
        primary.ForwardStack.Clear();

        Func<FrameworkElement> builder = section switch
        {
            "library" => () => _shelf.Create(CreateCallbacks(), this),
            "downloads" => () => LibraryAndSettingsViews.CreateDownloadsView(this, CreateCallbacks()),
            "subscriptions" => () => LibraryAndSettingsViews.CreateSubscriptionsView(this, CreateCallbacks()),
            "sources" => () => LibraryAndSettingsViews.CreateSourceManageView(
                src => OpenSource(src.Key, returnView: CurrentActiveView)),
            "settings" => () => LibraryAndSettingsViews.CreateSettingsView(this),
            _ => BuildDiscoverBuilder(domainFilter),
        };

        NavigateInActiveTab(builder, recordHistory: false, returnView: null, targetTab: primary);
    }

    private Grid BuildOnboardingOverlay(ParkBrushScheme c)
    {
        var overlay = new Grid
        {
            Background = c.Surface,
            Visibility = Visibility.Collapsed,
        };

        var card = new StackPanel
        {
            MaxWidth = 520,
            Spacing = 20,
            Padding = new Thickness(36),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
            Background = c.Card,
            CornerRadius = new CornerRadius(20),
            BorderBrush = c.OutlineVariant,
            BorderThickness = new Thickness(1),
        };

        var settings = AppSettings.Instance;
        var stage = settings.AdultConfirmed ? 1 : 0;
        var interests = settings.HomeCategories.Count == 0
            ? settings.DomainOrder.ToHashSet(StringComparer.Ordinal) : settings.HomeCategories.ToHashSet(StringComparer.Ordinal);
        var appLock = settings.AppLock;

        void ShowStage()
        {
            card.Children.Clear();
            card.Children.Add(ParkKit.SerifHeader(stage switch
            {
                0 => "HentaiPark",
                1 => L.Tr("隐私偏好"),
                _ => L.Tr("感兴趣的分类"),
            }, 28));
            if (stage == 0)
            {
                card.Children.Add(new TextBlock { Text = L.Tr("本应用仅面向已满 18 周岁的成年人，请在当地法律允许范围内使用。"),
                    TextWrapping = TextWrapping.Wrap });
                card.Children.Add(ParkKit.PrimaryButton(L.Tr("我已满 18 周岁并进入"), "\uE73E", () =>
                {
                    settings.AdultConfirmed = true;
                    stage = 1;
                    ShowStage();
                }));
            }
            else if (stage == 1)
            {
                var covers = new CheckBox { Content = L.Tr("模糊封面"), IsChecked = settings.BlurCovers };
                var capture = new CheckBox { Content = L.Tr("安全屏幕"), IsChecked = settings.SecureScreen };
                var identity = new CheckBox { Content = L.Tr("应用锁"), IsChecked = appLock };
                covers.Click += (_, _) => settings.BlurCovers = covers.IsChecked == true;
                capture.Click += (_, _) => settings.SecureScreen = capture.IsChecked == true;
                card.Children.Add(covers);
                card.Children.Add(capture);
                card.Children.Add(identity);
                var error = new TextBlock { TextWrapping = TextWrapping.Wrap };
                card.Children.Add(error);
                card.Children.Add(ParkKit.PrimaryButton(L.Tr("下一步"), "\uE76C", async () =>
                {
                    card.IsHitTestVisible = false;
                    try
                    {
                        if (identity.IsChecked == true && !appLock &&
                            !await NativeWindowHelper.AuthenticateWindowsHelloAsync(this, L.Tr("验证身份以开启应用锁")))
                        {
                            identity.IsChecked = false;
                            error.Text = L.Tr("未完成：{items}").Replace("{items}", L.Tr("应用锁"));
                            return;
                        }
                        appLock = identity.IsChecked == true;
                        stage = 2;
                        ShowStage();
                    }
                    finally { card.IsHitTestVisible = true; }
                }));
            }
            else
            {
                var error = new TextBlock { TextWrapping = TextWrapping.Wrap };
                var saving = false;
                async Task Complete(bool skip)
                {
                    if (saving || (!skip && interests.Count == 0)) return;
                    saving = true;
                    card.IsHitTestVisible = false;
                    try
                    {
                        settings.AppLock = appLock;
                        settings.HomeCategories = skip ? [] : settings.DomainOrder.Where(interests.Contains).ToArray();
                        await settings.FlushAsync();
                        settings.Onboarded = true;
                        await settings.FlushAsync();
                        if (_standaloneWork is null) SelectPrimarySection("discover", null);
                        RefreshOverlaysVisibility();
                    }
                    catch { settings.Onboarded = false; error.Text = L.Tr("保存失败，请重试"); }
                    finally { saving = false; card.IsHitTestVisible = true; }
                }
                var finish = ParkKit.PrimaryButton(L.Tr("完成"), "\uE73E", async () => await Complete(false));
                finish.IsEnabled = interests.Count > 0;
                foreach (var id in settings.DomainOrder)
                {
                    var choice = new CheckBox { Content = L.DomainDisplayName(id), IsChecked = interests.Contains(id) };
                    choice.Checked += (_, _) => { interests.Add(id); finish.IsEnabled = true; };
                    choice.Unchecked += (_, _) => { interests.Remove(id); finish.IsEnabled = interests.Count > 0; };
                    card.Children.Add(choice);
                }
                card.Children.Add(ParkKit.TonalButton(L.Tr("上一步"), onClick: () => { stage = 1; ShowStage(); }));
                card.Children.Add(ParkKit.TonalButton(L.Tr("跳过"), onClick: async () => await Complete(true)));
                card.Children.Add(error);
                card.Children.Add(finish);
            }
        }
        ShowStage();
        overlay.Children.Add(new ScrollViewer { Content = card, VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            VerticalContentAlignment = VerticalAlignment.Center, Padding = new Thickness(12) });
        return overlay;
    }

    private Grid BuildLockOverlay(ParkBrushScheme c)
    {
        var overlay = new Grid
        {
            Background = c.Surface,
            Visibility = Visibility.Collapsed,
        };

        var panel = new StackPanel
        {
            Spacing = 16,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };
        panel.Children.Add(new FontIcon
        {
            Glyph = "\uE72E",
            FontSize = 42,
            Foreground = c.Primary,
            HorizontalAlignment = HorizontalAlignment.Center,
        });
        panel.Children.Add(new TextBlock
        {
            Text = L.Tr("HentaiPark 已锁定"),
            FontFamily = ParkTheme.SerifFont,
            FontSize = 24,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            Foreground = c.OnSurface,
            HorizontalAlignment = HorizontalAlignment.Center,
        });

        var unlockBtn = ParkKit.PrimaryButton(L.Tr("Windows Hello 解锁"), "\uE928", async () => await VerifyUnlockAsync());
        unlockBtn.HorizontalAlignment = HorizontalAlignment.Center;
        panel.Children.Add(unlockBtn);

        overlay.Children.Add(panel);
        return overlay;
    }

    private static Grid BuildShutdownOverlay(ParkBrushScheme c)
    {
        var overlay = new Grid
        {
            Background = c.Surface,
            Opacity = 0.94,
            Visibility = Visibility.Collapsed,
        };
        var sp = new StackPanel
        {
            Spacing = 14,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };
        sp.Children.Add(new ProgressRing { IsActive = true, Width = 36, Height = 36 });
        sp.Children.Add(new TextBlock
        {
            Text = L.Tr("正在安全保存数据并关闭运行时…"),
            FontFamily = ParkTheme.SansFont,
            FontSize = 14,
            Foreground = c.OnSurface,
        });
        overlay.Children.Add(sp);
        return overlay;
    }

    private void RefreshOverlaysVisibility()
    {
        if (_onboardingOverlay is null) return;
        if (IsGated) StopVerification?.Invoke();
        var needsOnboarding = !AppSettings.Instance.AdultConfirmed || !AppSettings.Instance.Onboarded;
        _onboardingOverlay.Visibility = needsOnboarding ? Visibility.Visible : Visibility.Collapsed;
        _lockOverlay.Visibility = (!needsOnboarding && _locked) ? Visibility.Visible : Visibility.Collapsed;
        foreach (var child in _rootGrid.Children.Take(2))
            child.Visibility = IsGated ? Visibility.Collapsed : Visibility.Visible;
        if (_toastHost is not null && IsGated) _toastHost.Visibility = Visibility.Collapsed;
        if (_compactPlayer is not null) _compactPlayer.Visibility = IsGated ? Visibility.Collapsed : Visibility.Visible;
    }

    internal void TogglePlayerOverlay(Border frame)
    {
        if (IsGated) return;
        if (_compactPlayer is not null)
        {
            NativeWindowHelper.ToggleCompactOverlay(this);
            RestorePlayerLayout();
            return;
        }
        if (frame.Child is not MediaPlayerElement player || !NativeWindowHelper.ToggleCompactOverlay(this)) return;
        _videoFrame = frame;
        frame.Child = null;
        _compactPlayer = new Grid { Background = new SolidColorBrush(Microsoft.UI.Colors.Black) };
        _compactPlayer.Children.Add(player);
        var restore = ParkKit.TonalButton(L.Tr("退出画中画"), "\uE8A7", onClick: () => TogglePlayerOverlay(frame));
        restore.HorizontalAlignment = HorizontalAlignment.Right;
        restore.VerticalAlignment = VerticalAlignment.Top;
        restore.Margin = new Thickness(8);
        _compactPlayer.Children.Add(restore);
        Grid.SetRowSpan(_compactPlayer, 2);
        _rootGrid.Children.Insert(_rootGrid.Children.IndexOf(_onboardingOverlay), _compactPlayer);
    }

    private void RestorePlayerLayout()
    {
        if (_compactPlayer is not { } layer || _videoFrame is not { } frame) return;
        var player = layer.Children[0];
        layer.Children.RemoveAt(0);
        _rootGrid.Children.Remove(layer);
        frame.Child = player;
        _compactPlayer = null;
        _videoFrame = null;
    }

    internal bool IsGated => _locked || !AppSettings.Instance.AdultConfirmed || !AppSettings.Instance.Onboarded || _closing;

    private static void StopLockTimer()
    {
        _lockTimer?.Stop();
        _inactiveSince = null;
    }

    private static void SetLocked(bool value)
    {
        StopLockTimer();
        _promptOnActivation = _locked = value;
        if (value) DesktopAudio.Pause();
        foreach (var window in OpenWindows)
        {
            window.RefreshOverlaysVisibility();
            window.ApplySecurityAndTheme();
        }
    }

    private async Task VerifyUnlockAsync()
    {
        if (!_locked || _unlockPromptOpen || !AppSettings.Instance.Onboarded || !AppSettings.Instance.AdultConfirmed) return;
        _promptOnActivation = false;
        _unlockPromptOpen = true;
        try
        {
            if (await NativeWindowHelper.AuthenticateWindowsHelloAsync(this, L.Tr("验证身份以解锁 HentaiPark")) && OpenWindows.Contains(this))
                SetLocked(false);
        }
        finally { _unlockPromptOpen = false; }
    }

    private void ApplySecurityAndTheme()
    {
        var secure = AppSettings.Instance.SecureScreen || AppSettings.Instance.AppLock || _locked;
        NativeWindowHelper.ApplySecureScreen(this, secure);
        if (_rootGrid is not null)
        {
            _rootGrid.RequestedTheme = ParkTheme.Current.IsDark ? ElementTheme.Dark : ElementTheme.Light;
        }
    }

    private void ApplyBackdrop()
    {
        SystemBackdrop = !ParkTheme.HighContrast && MicaController.IsSupported()
            ? new MicaBackdrop { Kind = MicaKind.BaseAlt } : null;
    }

    private void OnContrastChanged(Microsoft.UI.System.ThemeSettings settings, object args)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            ParkTheme.HighContrast = _systemTheme.HighContrast;
            ApplyBackdrop();
            RefreshWindowTheme();
        });
    }

    private void OnSettingsChanged(SettingsDomain domain, string key)
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (_incognitoPill is not null)
                _incognitoPill.Visibility = AppSettings.Instance.Incognito ? Visibility.Visible : Visibility.Collapsed;

            if (key is "secureScreen" or "appLock")
                ApplySecurityAndTheme();
            if (key == "appLock" && !AppSettings.Instance.AppLock) SetLocked(false);
            if (key is "adultConfirmed" or "onboarded") RefreshOverlaysVisibility();
            if (key == "domainOrder" && _navView?.MenuItems.OfType<NavigationViewItem>()
                .FirstOrDefault(item => Equals(item.Tag, "discover")) is { } discover)
            {
                var items = discover.MenuItems;
                var order = AppSettings.Instance.DomainOrder;
                for (var i = 0; i < order.Count; i++)
                {
                    var item = items.OfType<NavigationViewItem>().FirstOrDefault(child => Equals(child.Tag, "domain:" + order[i]));
                    if (item == null || items.IndexOf(item) == i) continue;
                    items.Remove(item);
                    items.Insert(i, item);
                }
            }

            if (key is "themeMode" or "seedColor" or "useSystemAccent")
                RefreshWindowTheme();
        });
    }

    private void RefreshWindowTheme()
    {
        ParkTheme.Refresh();
        _rootGrid.RequestedTheme = ParkTheme.Current.IsDark ? ElementTheme.Dark : ElementTheme.Light;
        NativeWindowHelper.ConfigureCustomTitleBar(this, _titleBarDragRegion, ParkTheme.Current.IsDark);
        RebuildTabStrip();
    }

    private void RefreshShellLocale()
    {
        DispatcherQueue.TryEnqueue(() =>
        {
            if (!OpenWindows.Contains(this) || _closing) return;
            _rootGrid.FlowDirection = L.IsRtl ? FlowDirection.RightToLeft : FlowDirection.LeftToRight;
            ToolTipService.SetToolTip(_backButton, L.Tr("返回"));
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(_backButton, L.Tr("返回"));
            _globalSearchBox.PlaceholderText = L.Tr("全局搜索、粘贴链接或输入番号 (Ctrl+K)");
            ((StackPanel)_incognitoPill.Child).Children.OfType<TextBlock>().Single().Text = L.Tr("无痕浏览");

            if (_standaloneWork is null)
            {
                var selected = (_navView.SelectedItem as NavigationViewItem)?.Tag as string;
                var expanded = ((NavigationViewItem)_navView.MenuItems[0]).IsExpanded;
                _restoringNavigation = true;
                try
                {
                    _navView.MenuItems.Clear();
                    _navView.FooterMenuItems.Clear();
                    PopulateNavigation(_navView);
                    var discover = (NavigationViewItem)_navView.MenuItems[0];
                    discover.IsExpanded = expanded;
                    _navView.SelectedItem = _navView.MenuItems.Concat(_navView.FooterMenuItems)
                        .Concat(discover.MenuItems).OfType<NavigationViewItem>()
                        .FirstOrDefault(item => Equals(item.Tag, selected));
                }
                finally { _restoringNavigation = false; }

                _tabs[0].Title = L.Tr("工作区");
                RebuildTabStrip();
                foreach (var tab in _tabs.Where(t => !t.IsPrimary))
                {
                    if (tab.StageHost.Child is ReaderSurface reader) reader.RefreshLabels?.Invoke();
                    else if (tab.CurrentBuilder is not null) tab.StageHost.Child = tab.CurrentBuilder();
                }
            }

            var primary = _tabs[0];
            if (primary.StageHost.Child is ReaderSurface primaryReader) primaryReader.RefreshLabels?.Invoke();
            else if (primary.CurrentBuilder is not null) primary.StageHost.Child = primary.CurrentBuilder();
            if (_compactPlayer?.Children.OfType<Button>().FirstOrDefault() is { } restore)
                ParkKit.SetTonalButtonLabel(restore, L.Tr("退出画中画"));

            var c = ParkTheme.Current;
            RefreshOverlay(ref _onboardingOverlay, BuildOnboardingOverlay(c));
            RefreshOverlay(ref _lockOverlay, BuildLockOverlay(c));
            RefreshOverlay(ref _shutdownOverlay, BuildShutdownOverlay(c));
            RefreshOverlaysVisibility();
        });
    }

    private void RefreshOverlay(ref Grid current, Grid next)
    {
        Grid.SetRowSpan(next, 2);
        _rootGrid.Children[_rootGrid.Children.IndexOf(current)] = next;
        current = next;
    }

    private void OnWindowActivated(object sender, WindowActivatedEventArgs args)
    {
        _active = args.WindowActivationState != WindowActivationState.Deactivated;
        if (_active && !_closing) _ = CheckBackup();
        static async Task CheckBackup()
        {
            try { await AppHost.Instance.Backups.AutomaticIfDueAsync(AppPaths.BackupsDir); }
            catch (Exception) { /* Backup settings exposes the failed check; the next activation can retry. */ }
        }
        if (!AppSettings.Instance.AppLock) return;
        if (_active)
        {
            if (_inactiveSince is long since && Environment.TickCount64 - since >= AppSettings.Instance.AppLockAfter * 1000L)
                SetLocked(true);
            StopLockTimer();
            if (_promptOnActivation)
                DispatcherQueue.TryEnqueue(async () => { if (_active && _promptOnActivation) await VerifyUnlockAsync(); });
            return;
        }
        if (_locked) return;
        // 同一消息循环内切换应用窗口不启动离开计时。
        DispatcherQueue.TryEnqueue(Microsoft.UI.Dispatching.DispatcherQueuePriority.Low, () =>
        {
            if (OpenWindows.Any(w => w._active) || OpenWindows.Count == 0 || _inactiveSince.HasValue || _locked || !AppSettings.Instance.AppLock) return;
            _inactiveSince = Environment.TickCount64;
            if (AppSettings.Instance.AppLockAfter == 0) { SetLocked(true); return; }
            if (_lockTimer is null)
            {
                _lockTimer = new DispatcherTimer();
                _lockTimer.Tick += (_, _) => SetLocked(true);
            }
            _lockTimer.Interval = TimeSpan.FromSeconds(AppSettings.Instance.AppLockAfter);
            _lockTimer.Start();
        });
    }

    private async void OnAppWindowClosing(AppWindow sender, AppWindowClosingEventArgs args)
    {
        StopVerification?.Invoke();
        if (_allowClose) return;
        if (OpenWindows.Count > 1)
        {
            var next = OpenWindows.First(w => w != this);
            AppHost.Instance.Sources.HostWindowHandle = NativeWindowHelper.GetHwnd(next);
            AppHost.Instance.JsEngine.ChangeParent(AppHost.Instance.Sources.HostWindowHandle);
            return;
        }
        if (AppSettings.Instance.CloseToTray && !_trayExitRequested && !_hiddenToTray && !_closing)
        {
            args.Cancel = true;
            _hiddenToTray = true;
            _tray ??= new WindowsTray(
                restore: () => DispatcherQueue.TryEnqueue(() =>
                {
                    _hiddenToTray = false;
                    NativeWindowHelper.Show(this);
                }),
                exit: () => DispatcherQueue.TryEnqueue(() =>
                {
                    _trayExitRequested = true;
                    _hiddenToTray = false;
                    _tray?.Dispose();
                    _tray = null;
                    NativeWindowHelper.Show(this);
                    Close();
                }),
                openLabel: L.Tr("打开"),
                exitLabel: L.Tr("退出"));
            NativeWindowHelper.Hide(this);
            return;
        }
        args.Cancel = true;
        if (_closing) return;
        _closing = true;
        if (_shutdownOverlay is not null)
            _shutdownOverlay.Visibility = Visibility.Visible;

        DesktopAudio.Pause();
        RestorePlayerLayout();
        // 先卸载页面，令播放进度进入写入队列，再关闭数据库。
        foreach (var tab in _tabs)
            tab.StageHost.Child = null;
        await Task.Yield();
        var ok = await AppHost.Instance.Shutdown.ExitAsync();
        if (ok)
        {
            _allowClose = true;
            Close();
        }
        else if (_shutdownOverlay is not null)
        {
            _closing = false;
            _shutdownOverlay.Visibility = Visibility.Collapsed;
            if (!AppHost.Instance.Shutdown.Detached && _activeTab.CurrentBuilder is not null)
                _activeTab.StageHost.Child = _activeTab.CurrentBuilder();
        }
    }
}
