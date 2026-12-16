using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using Park.App.Controls;
using Park.App.Interop;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;

namespace Park.App.Views;

internal sealed class OnboardingView : Grid
{
    private readonly Window _owner;
    private readonly ParkBrushScheme _colors;
    private readonly Action _completed;
    private readonly AppSettings _settings = AppSettings.Instance;
    private readonly HashSet<string> _interests;
    private readonly StackPanel _body = new() { Spacing = 16 };
    private readonly ScrollViewer _scroll = new()
    {
        HorizontalScrollMode = ScrollMode.Disabled,
        HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
        VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
        HorizontalContentAlignment = HorizontalAlignment.Stretch,
        IsTabStop = false,
    };
    private readonly FlowWrapPanel _actions = new() { HorizontalSpacing = 8, VerticalSpacing = 8, HorizontalAlignment = HorizontalAlignment.Right };
    private readonly TextBlock _error = new() { TextWrapping = TextWrapping.Wrap, Visibility = Visibility.Collapsed };
    private bool _appLock;
    private readonly ContentControl _navigation = new() { IsTabStop = false, HorizontalContentAlignment = HorizontalAlignment.Stretch };

    public OnboardingView(Window owner, ParkBrushScheme colors, Action completed)
    {
        _owner = owner;
        _colors = colors;
        _completed = completed;
        _appLock = _settings.AppLock;
        var saved = _settings.HomeCategories;
        _interests = (saved.Count == 0 ? _settings.DomainOrder : saved).ToHashSet(StringComparer.Ordinal);
        Visibility = Visibility.Collapsed;
        Background = colors.Surface;
        Padding = new Thickness(16, 48, 16, 16);
        ApplyAccent(colors);

        // Only the content scrolls. Keep navigation and save errors within reach at large text sizes.
        var sheet = new Grid
        {
            MaxWidth = 656, VerticalAlignment = VerticalAlignment.Center,
            Background = colors.Card, CornerRadius = new CornerRadius(16),
            BorderBrush = colors.OutlineVariant, BorderThickness = new Thickness(1),
        };
        sheet.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        sheet.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        _scroll.Content = _body;
        sheet.Children.Add(_scroll);
        var footer = new StackPanel
        {
            Background = colors.Workspace, Spacing = 8,
            BorderBrush = colors.OutlineVariant, BorderThickness = new Thickness(0, 1, 0, 0),
        };
        _error.Foreground = colors.Error;
        AutomationProperties.SetLiveSetting(_error, AutomationLiveSetting.Assertive);
        footer.Children.Add(_error);
        _navigation.Content = _actions;
        footer.Children.Add(_navigation);
        SetRow(footer, 1);
        sheet.Children.Add(footer);
        Children.Add(sheet);
        SizeChanged += (_, e) =>
        {
            bool compact = e.NewSize.Width < 640 || e.NewSize.Height < 620;
            _body.Margin = new Thickness(compact ? 16 : 24);
            _body.Spacing = compact ? 10 : 16;
            footer.Padding = compact ? new Thickness(16, 12, 16, 12) : new Thickness(24, 16, 24, 16);
        };
        if (_settings.AdultConfirmed) ShowPrivacy();
        else ShowAgeCheck();
    }

    private void ApplyAccent(ParkBrushScheme colors)
    {
        // Use the app's live brushes for the native checked, mixed and hover states.
        foreach (var (state, fill) in new[] { ("", colors.Primary), ("PointerOver", colors.PrimaryPointerOver), ("Pressed", colors.PrimaryPressed) })
        {
            Resources["ToggleSwitchFillOn" + state] = fill;
            Resources["ToggleSwitchStrokeOn" + state] = fill;
            Resources["ToggleSwitchKnobFillOn" + state] = colors.OnPrimary;
            foreach (string value in new[] { "Checked", "Indeterminate" })
            {
                Resources["CheckBoxCheckBackgroundFill" + value + state] = fill;
                Resources["CheckBoxCheckBackgroundStroke" + value + state] = fill;
                Resources["CheckBoxCheckGlyphForeground" + value + state] = colors.OnPrimary;
            }
        }
    }

    private TextBlock Text(string value, double size = 14) => new()
    {
        Text = value, FontFamily = ParkTheme.SansFont, FontSize = size,
        Foreground = _colors.OnSurfaceVariant, TextWrapping = TextWrapping.Wrap,
    };

    private void BeginStep(int number, string title)
    {
        _body.Children.Clear();
        _actions.Children.Clear();
        _error.Visibility = Visibility.Collapsed;
        _scroll.ChangeView(null, 0, null, true);

        var header = new Grid { ColumnSpacing = 12 };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        header.ColumnDefinitions.Add(new ColumnDefinition());
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var logo = new Image
        {
            Width = 40, Height = 40,
            Source = new BitmapImage(new Uri("ms-appx:///Branding/app_icon.png")) { DecodePixelWidth = 120 },
        };
        header.Children.Add(new Border { Child = logo, CornerRadius = new CornerRadius(10), VerticalAlignment = VerticalAlignment.Center });
        var brand = ParkKit.SerifHeader("HentaiPark", 21);
        brand.VerticalAlignment = VerticalAlignment.Center;
        SetColumn(brand, 1);
        header.Children.Add(brand);
        var steps = Text($"{number} / 3");
        steps.FlowDirection = FlowDirection.LeftToRight;
        steps.VerticalAlignment = VerticalAlignment.Center;
        SetColumn(steps, 2);
        header.Children.Add(steps);
        _body.Children.Add(header);
        var progress = new Grid { ColumnSpacing = 4, Height = 3, Margin = new Thickness(0, 0, 0, 8) };
        for (int i = 0; i < 3; i++)
        {
            progress.ColumnDefinitions.Add(new ColumnDefinition());
            var segment = new Border { Background = i < number ? _colors.Primary : _colors.OutlineVariant, CornerRadius = new CornerRadius(2) };
            SetColumn(segment, i);
            progress.Children.Add(segment);
        }
        _body.Children.Add(progress);
        var heading = ParkKit.SerifHeader(title, 26);
        AutomationProperties.SetHeadingLevel(heading, AutomationHeadingLevel.Level1);
        _body.Children.Add(heading);
    }

    private Button AddAction(string label, Action click, bool primary = false)
    {
        var button = primary ? ParkKit.PrimaryButton(label) : ParkKit.TonalButton(label);
        button.Content = new TextBlock { Text = label, TextWrapping = TextWrapping.Wrap, FontFamily = ParkTheme.SansFont };
        button.FontWeight = primary ? FontWeights.SemiBold : FontWeights.Normal;
        button.MinHeight = 40;
        button.MinWidth = 96;
        button.Click += (_, _) => { if (_navigation.IsEnabled) click(); };
        _actions.Children.Add(button);
        return button;
    }

    private void ShowAgeCheck()
    {
        BeginStep(1, L.Tr("年龄确认"));
        var notice = Text(L.Tr("本应用仅面向已满 18 周岁的成年人，请在当地法律允许范围内使用。"), 16);
        notice.Foreground = _colors.OnSurface;
        _body.Children.Add(notice);
        _body.Children.Add(Text(L.Tr("应用本身不存放内容，作品都来自你启用的站点。")));
        AddAction(L.Tr("退出"), _owner.Close).MinWidth = 72;
        AddAction(L.Tr("我已满 18 周岁并进入"), () =>
        {
            _settings.AdultConfirmed = true;
            ShowPrivacy();
        }, primary: true);
    }

    private void ShowPrivacy()
    {
        BeginStep(2, L.Tr("隐私偏好"));
        var covers = AddPreference(L.Tr("模糊作品封面"), L.Tr("在列表与预览中模糊所有封面"), _settings.BlurCovers);
        var capture = AddPreference(L.Tr("防截屏"), L.Tr("在支持的系统上，截图和屏幕共享会隐藏此窗口。"), _settings.SecureScreen);
        var identity = AddPreference(L.Tr("应用锁"), L.Tr("使用 Windows Hello 验证身份后解锁。"), _appLock);
        covers.Toggled += (_, _) => _settings.BlurCovers = covers.IsOn;
        capture.Toggled += (_, _) => _settings.SecureScreen = capture.IsOn;
        AddAction(L.Tr("下一步"), async () =>
        {
            if (identity.IsOn && !_appLock)
            {
                SetBusy(true);
                bool verified = await NativeWindowHelper.AuthenticateWindowsHelloAsync(_owner, L.Tr("验证身份以开启应用锁"));
                SetBusy(false);
                if (!verified)
                {
                    identity.IsOn = false;
                    ShowError(L.Tr("未完成：{items}").Replace("{items}", L.Tr("应用锁")));
                    identity.Focus(FocusState.Programmatic);
                    return;
                }
            }
            _appLock = identity.IsOn;
            ShowInterests();
        }, primary: true);
        if (IsLoaded) covers.Focus(FocusState.Programmatic);
    }

    private ToggleSwitch AddPreference(string label, string description, bool enabled)
    {
        var row = new Grid { ColumnSpacing = 16 };
        row.ColumnDefinitions.Add(new ColumnDefinition());
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var copy = new StackPanel { Spacing = 4 };
        var name = Text(label, 16);
        name.Foreground = _colors.OnSurface;
        name.FontWeight = FontWeights.SemiBold;
        copy.Children.Add(name);
        copy.Children.Add(Text(description));
        row.Children.Add(copy);
        var toggle = new ToggleSwitch
        {
            IsOn = enabled, OnContent = "", OffContent = "", MinWidth = 0,
            VerticalAlignment = VerticalAlignment.Center,
        };
        AutomationProperties.SetName(toggle, label);
        AutomationProperties.SetHelpText(toggle, description);
        SetColumn(toggle, 1);
        row.Children.Add(toggle);
        _body.Children.Add(row);
        return toggle;
    }

    private void ShowInterests()
    {
        BeginStep(3, L.Tr("感兴趣的分类"));
        _body.Children.Add(Text(L.Tr("发现页会为这些分类放上书架。所有分类仍可在发现页顶部切换。")));
        AddAction(L.Tr("上一步"), ShowPrivacy);
        AddAction(L.Tr("跳过"), async () => await CompleteAsync(true));
        var finish = AddAction(L.Tr("开始使用"), async () => await CompleteAsync(false), primary: true);
        var domains = _settings.DomainOrder;
        _interests.IntersectWith(domains);
        var all = new CheckBox { Content = L.Tr("全选"), MinWidth = 0 };
        var count = Text("");
        count.VerticalAlignment = VerticalAlignment.Center;
        AutomationProperties.SetLiveSetting(count, AutomationLiveSetting.Polite);
        var bar = new Grid { ColumnSpacing = 16, BorderBrush = _colors.OutlineVariant,
            BorderThickness = new Thickness(0, 0, 0, 1), Padding = new Thickness(0, 0, 0, 8) };
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        bar.ColumnDefinitions.Add(new ColumnDefinition());
        SetColumn(count, 1);
        bar.Children.Add(all);
        bar.Children.Add(count);
        _body.Children.Add(bar);
        var choices = new Grid { ColumnSpacing = 12, RowSpacing = 4 };
        _body.Children.Add(choices);

        void UpdateSelection()
        {
            finish.IsEnabled = _interests.Count > 0;
            count.Text = finish.IsEnabled
                ? L.Tr("已选 {count}").Replace("{count}", _interests.Count.ToString())
                : L.Tr("请至少选择一个分类，或跳过此步。");
            all.IsChecked = _interests.Count == domains.Count ? true : _interests.Count == 0 ? false : null;
        }
        foreach (var id in domains)
        {
            var label = Text(L.DomainDisplayName(id));
            label.Foreground = _colors.OnSurface;
            var choice = new CheckBox { Content = label, IsChecked = _interests.Contains(id), MinWidth = 0, HorizontalAlignment = HorizontalAlignment.Stretch };
            choice.Click += (_, _) =>
            {
                if (choice.IsChecked == true) _interests.Add(id);
                else _interests.Remove(id);
                UpdateSelection();
            };
            choices.Children.Add(choice);
        }
        all.Click += (_, _) =>
        {
            bool select = _interests.Count != domains.Count;
            _interests.Clear();
            if (select) _interests.UnionWith(domains);
            foreach (CheckBox choice in choices.Children) choice.IsChecked = select;
            UpdateSelection();
        };
        UpdateSelection();

        void ArrangeChoices(double width)
        {
            int columns = Math.Clamp((int)(width / 184), 1, 3);
            if (columns == choices.ColumnDefinitions.Count) return;
            choices.ColumnDefinitions.Clear();
            choices.RowDefinitions.Clear();
            for (int i = 0; i < columns; i++) choices.ColumnDefinitions.Add(new ColumnDefinition());
            for (int i = 0; i < choices.Children.Count; i++)
            {
                if (i % columns == 0) choices.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                var choice = (CheckBox)choices.Children[i];
                SetColumn(choice, i % columns);
                SetRow(choice, i / columns);
            }
        }
        ArrangeChoices(_body.ActualWidth);
        choices.SizeChanged += (_, e) => ArrangeChoices(e.NewSize.Width);
        all.Focus(FocusState.Programmatic);
    }

    private void SetBusy(bool busy)
    {
        _scroll.IsEnabled = !busy;
        _navigation.IsEnabled = !busy;
        if (busy) _error.Visibility = Visibility.Collapsed;
    }

    private void ShowError(string message)
    {
        _error.Text = message;
        _error.Visibility = Visibility.Visible;
    }

    private async Task CompleteAsync(bool skip)
    {
        if (!skip && _interests.Count == 0) return;
        SetBusy(true);
        try
        {
            _settings.AppLock = _appLock;
            _settings.HomeCategories = skip ? [] : _settings.DomainOrder.Where(_interests.Contains).ToArray();
            await _settings.FlushAsync();
            _settings.Onboarded = true;
            await _settings.FlushAsync();
            _completed();
        }
        catch
        {
            _settings.Onboarded = false;
            ShowError(L.Tr("保存失败，请重试"));
        }
        finally { SetBusy(false); }
    }
}
