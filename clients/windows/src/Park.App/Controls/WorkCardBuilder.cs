using System.Runtime.InteropServices.WindowsRuntime;
using System.Text.Json.Nodes;
using Microsoft.UI.Input;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Park.App.Services;
using Park.App.Shell;
using Park.App.Theme;
using Park.App.Views;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage.Streams;
using Windows.System;
using Windows.UI.Core;

namespace Park.App.Controls;

public sealed record WorkNavigationCallbacks(
    Action<WorkItem, bool> OpenWork,
    Action<WorkItem> OpenInNewWindow,
    Action<string, string, JsonObject?>? SearchTagInSource = null);

public static class WorkCardBuilder
{
    private static readonly SolidColorBrush ScrimPillBrush = new(Windows.UI.Color.FromArgb(195, 17, 16, 15));
    private static readonly SolidColorBrush PillTextBrush = new(Windows.UI.Color.FromArgb(255, 245, 243, 239));
    private static readonly SolidColorBrush ProgressTrackBrush = new(Windows.UI.Color.FromArgb(150, 0, 0, 0));

    public static Button CreateCard(
        WorkItem item,
        WorkNavigationCallbacks callbacks,
        double width = 186,
        bool showSource = true,
        string? shelfStatus = null,
        Action<Button, TextBlock>? bindTitle = null,
        double? aspectRatio = null,
        double? progressRatio = null,
        bool isFavorite = false,
        string? rankLabel = null)
    {
        var c = ParkTheme.Current;
        var srcManifest = AppHost.Instance.Sources.GetSource(item.Source)?.Manifest;
        var isLive = srcManifest?.Category == "live";
        var aspect = Math.Clamp(aspectRatio ?? CoverLayoutHelper.ItemAspect(item, srcManifest?.Category), 0.5, 1.9);

        var hasFixedWidth = !double.IsNaN(width) && width > 20;
        var innerInitialWidth = hasFixedWidth ? Math.Max(64, width - 12) : 174;
        var initialCoverHeight = Math.Round(innerInitialWidth / aspect);

        var coverHost = new Grid
        {
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Height = initialCoverHeight,
            Background = c.ContainerHigh,
            CornerRadius = new CornerRadius(10),
            BorderBrush = c.SubtleBorder,
            BorderThickness = new Thickness(0.8),
        };
        coverHost.SizeChanged += (_, args) =>
        {
            if (args.NewSize.Width <= 20) return;
            var targetH = Math.Round(args.NewSize.Width / aspect);
            if (targetH > 0 && Math.Abs(coverHost.Height - targetH) > 0.5)
                coverHost.Height = targetH;
        };

        // Semantic icon placeholder per DESIGN.md (never broken-image icon)
        var placeholderIcon = new FontIcon
        {
            Glyph = ParkKit.MediaSemanticGlyph(item.MediaKind),
            FontSize = 28,
            Foreground = c.OnSurfaceVariant,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };
        coverHost.Children.Add(placeholderIcon);

        var img = new Image
        {
            Stretch = Stretch.Uniform,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };
        coverHost.Children.Add(img);

        if (!string.IsNullOrEmpty(item.Cover))
        {
            var decodeWidth = hasFixedWidth ? Math.Clamp((int)Math.Ceiling(innerInitialWidth * 2), 180, 560) : 360;
            BindCover(srcManifest, item.Cover, img, placeholderIcon, item.CoverBlurred, decodeWidth);
        }

        // Top-left badge: rank pill OR language/badge pill (omitted on live cards per DESIGN.md)
        if (!string.IsNullOrEmpty(rankLabel))
        {
            coverHost.Children.Add(new Border
            {
                HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(7),
                Padding = new Thickness(7, 2, 7, 2),
                CornerRadius = new CornerRadius(6),
                Background = c.Primary,
                Child = new TextBlock
                {
                    Text = rankLabel,
                    FontFamily = ParkTheme.MonoFont,
                    FontSize = 11,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = c.OnPrimary,
                },
            });
        }
        else if (!isLive && (!string.IsNullOrEmpty(item.Language) || !string.IsNullOrEmpty(item.Badge)))
        {
            var badgeText = !string.IsNullOrEmpty(item.Language) ? item.Language.ToUpperInvariant() : item.Badge;
            coverHost.Children.Add(new Border
            {
                HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(7),
                Padding = new Thickness(6, 2, 6, 2),
                CornerRadius = new CornerRadius(6),
                Background = ScrimPillBrush,
                Child = new TextBlock
                {
                    Text = badgeText,
                    FontFamily = ParkTheme.SansFont,
                    FontSize = 10.5,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = PillTextBrush,
                },
            });
        }

        // Top-right favorite star indicator
        if (!isLive && isFavorite)
        {
            coverHost.Children.Add(new Border
            {
                HorizontalAlignment = HorizontalAlignment.Right,
                VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(7),
                Padding = new Thickness(5, 4, 5, 4),
                CornerRadius = new CornerRadius(6),
                Background = ScrimPillBrush,
                Child = new FontIcon
                {
                    Glyph = "\uE735",
                    FontSize = 11,
                    Foreground = c.Primary,
                },
            });
        }

        // Bottom-right duration pill on cover
        var showDurationOnCover = !isLive && !string.IsNullOrEmpty(item.Duration);
        if (showDurationOnCover)
        {
            coverHost.Children.Add(new Border
            {
                HorizontalAlignment = HorizontalAlignment.Right,
                VerticalAlignment = VerticalAlignment.Bottom,
                Margin = new Thickness(7, 0, 7, progressRatio is > 0 ? 8 : 7),
                Padding = new Thickness(6, 2, 6, 2),
                CornerRadius = new CornerRadius(6),
                Background = ScrimPillBrush,
                Child = new TextBlock
                {
                    Text = item.Duration,
                    FontFamily = ParkTheme.MonoFont,
                    FontSize = 10.5,
                    FontWeight = FontWeights.SemiBold,
                    Foreground = PillTextBrush,
                },
            });
        }

        // Bottom 3px reading / watch progress bar overlaid on cover
        if (progressRatio is double ratio && double.IsFinite(ratio) && ratio > 0.0)
        {
            var clamped = Math.Clamp(ratio, 0.04, 1.0);
            var barGrid = new Grid
            {
                Height = 3,
                VerticalAlignment = VerticalAlignment.Bottom,
                HorizontalAlignment = HorizontalAlignment.Stretch,
                Background = ProgressTrackBrush,
            };
            barGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(clamped, GridUnitType.Star) });
            barGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(Math.Max(0.0001, 1.0 - clamped), GridUnitType.Star) });
            var fill = new Border { Background = c.Primary };
            barGrid.Children.Add(fill);
            coverHost.Children.Add(barGrid);
        }

        // Subtle 4% hover highlight scrim (never changes geometry per WINDOWS.md)
        var hoverOverlay = new Border
        {
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(14, 255, 255, 255)),
            Opacity = 0,
            IsHitTestVisible = false,
            CornerRadius = new CornerRadius(10),
        };
        coverHost.Children.Add(hoverOverlay);

        var rootStack = new StackPanel
        {
            HorizontalAlignment = HorizontalAlignment.Stretch,
            Spacing = 5,
        };
        rootStack.Children.Add(coverHost);

        // Live cards only show cover per DESIGN.md
        TextBlock? title = null;
        if (!isLive)
        {
            var scale = CoverLayoutHelper.TextScaleFactor();
            var twoLineHeight = Math.Ceiling(36 * scale);
            title = new TextBlock
            {
                Text = item.Title,
                FontFamily = ParkTheme.SansFont,
                FontSize = 13,
                LineHeight = 18,
                FontWeight = FontWeights.SemiBold,
                Foreground = c.OnSurface,
                MaxLines = 2,
                MinHeight = twoLineHeight,
                MaxHeight = twoLineHeight + 2,
                TextTrimming = TextTrimming.CharacterEllipsis,
                TextWrapping = TextWrapping.Wrap,
            };
            rootStack.Children.Add(title);

            var metaParts = new List<string>();
            if (showSource) metaParts.Add(srcManifest?.Name ?? item.Source);
            if (!string.IsNullOrEmpty(shelfStatus)) metaParts.Add(shelfStatus);
            if (item.Pages is > 0) metaParts.Add(L.Tr("{count} 页", new Dictionary<string, object?> { ["count"] = item.Pages }));
            if (!showDurationOnCover && !string.IsNullOrEmpty(item.Duration)) metaParts.Add(item.Duration);
            if (!string.IsNullOrEmpty(item.WorkCode)) metaParts.Add(item.WorkCode);

            rootStack.Children.Add(new TextBlock
            {
                Text = metaParts.Count > 0 ? string.Join(" · ", metaParts) : " ",
                FontFamily = ParkTheme.SansFont,
                FontSize = 11.5,
                Foreground = c.OnSurfaceVariant,
                MaxLines = 1,
                TextTrimming = TextTrimming.CharacterEllipsis,
                TextWrapping = TextWrapping.NoWrap,
                Opacity = metaParts.Count > 0 ? 1.0 : 0.0,
            });
        }

        var button = WorkButton(item, callbacks, rootStack, card: true, coverHost: coverHost, hoverOverlay: hoverOverlay);
        if (hasFixedWidth) button.Width = width;
        if (title is not null) bindTitle?.Invoke(button, title);
        return button;
    }

    public static Button CreateListRow(
        WorkItem item,
        WorkNavigationCallbacks callbacks,
        bool showSource = true,
        string? shelfStatus = null,
        double? progressRatio = null)
    {
        var c = ParkTheme.Current;
        var srcManifest = AppHost.Instance.Sources.GetSource(item.Source)?.Manifest;
        var noCoverTextList = item.MediaKind == "novel" && string.IsNullOrEmpty(item.Cover);

        var aspect = CoverLayoutHelper.ItemAspect(item, srcManifest?.Category);
        double thumbW, thumbH;
        if (aspect >= 1.25)
        {
            thumbW = 120;
            thumbH = Math.Round(thumbW / Math.Min(aspect, 1.85));
        }
        else if (aspect >= 0.9)
        {
            thumbW = 84;
            thumbH = Math.Round(thumbW / aspect);
        }
        else
        {
            thumbW = 70;
            thumbH = Math.Clamp(Math.Round(thumbW / aspect), 84, 112);
        }

        var grid = new Grid { ColumnSpacing = 14, Padding = new Thickness(12, 10, 12, 10) };
        if (!noCoverTextList)
        {
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(thumbW) });
        }
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var textCol = 0;
        if (!noCoverTextList)
        {
            textCol = 1;
            var thumbBox = new Grid
            {
                Width = thumbW,
                Height = thumbH,
                CornerRadius = new CornerRadius(8),
                Background = c.ContainerHigh,
                BorderBrush = c.SubtleBorder,
                BorderThickness = new Thickness(0.8),
                VerticalAlignment = VerticalAlignment.Center,
            };
            var icon = new FontIcon
            {
                Glyph = ParkKit.MediaSemanticGlyph(item.MediaKind),
                FontSize = 20,
                Foreground = c.OnSurfaceVariant,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            };
            var img = new Image { Stretch = Stretch.Uniform };
            thumbBox.Children.Add(icon);
            thumbBox.Children.Add(img);
            if (!string.IsNullOrEmpty(item.Cover))
                BindCover(srcManifest, item.Cover, img, icon, item.CoverBlurred, decodePixelWidth: (int)Math.Ceiling(thumbW * 2));

            if (progressRatio is double ratio && double.IsFinite(ratio) && ratio > 0.0)
            {
                var clamped = Math.Clamp(ratio, 0.04, 1.0);
                var barGrid = new Grid
                {
                    Height = 3,
                    VerticalAlignment = VerticalAlignment.Bottom,
                    HorizontalAlignment = HorizontalAlignment.Stretch,
                    Background = ProgressTrackBrush,
                };
                barGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(clamped, GridUnitType.Star) });
                barGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(Math.Max(0.0001, 1.0 - clamped), GridUnitType.Star) });
                barGrid.Children.Add(new Border { Background = c.Primary });
                thumbBox.Children.Add(barGrid);
            }

            Grid.SetColumn(thumbBox, 0);
            grid.Children.Add(thumbBox);
        }

        var info = new StackPanel { Spacing = 4, VerticalAlignment = VerticalAlignment.Center };
        info.Children.Add(new TextBlock
        {
            Text = item.Title,
            FontFamily = item.MediaKind is "article" or "novel" ? ParkTheme.SerifFont : ParkTheme.SansFont,
            FontSize = 15,
            FontWeight = FontWeights.SemiBold,
            Foreground = c.OnSurface,
            MaxLines = 2,
            TextTrimming = TextTrimming.CharacterEllipsis,
            TextWrapping = TextWrapping.Wrap,
        });

        if (!string.IsNullOrEmpty(item.Subtitle))
        {
            info.Children.Add(new TextBlock
            {
                Text = item.Subtitle,
                FontFamily = ParkTheme.SansFont,
                FontSize = 12.5,
                Foreground = c.OnSurfaceVariant,
                MaxLines = 2,
                TextTrimming = TextTrimming.CharacterEllipsis,
                TextWrapping = TextWrapping.Wrap,
            });
        }

        var meta = new List<string>();
        if (showSource) meta.Add(srcManifest?.Name ?? item.Source);
        if (!string.IsNullOrEmpty(shelfStatus)) meta.Add(shelfStatus);
        if (!string.IsNullOrEmpty(item.Language)) meta.Add(item.Language);
        if (item.Authors.Count > 0) meta.Add(string.Join(", ", item.Authors));
        if (item.Pages is > 0) meta.Add(L.Tr("{count} 页", new Dictionary<string, object?> { ["count"] = item.Pages }));
        if (!string.IsNullOrEmpty(item.Duration)) meta.Add(item.Duration);
        if (item.Rating is > 0) meta.Add(L.Tr("评分 {rating}", new Dictionary<string, object?> { ["rating"] = $"{item.Rating:F1}" }));
        if (!string.IsNullOrEmpty(item.Uploaded)) meta.Add(item.Uploaded);

        if (meta.Count > 0)
        {
            info.Children.Add(new TextBlock
            {
                Text = string.Join(" · ", meta),
                FontFamily = ParkTheme.SansFont,
                FontSize = 12,
                Foreground = c.OnSurfaceVariant,
                MaxLines = 1,
                TextTrimming = TextTrimming.CharacterEllipsis,
                TextWrapping = TextWrapping.NoWrap,
            });
        }

        Grid.SetColumn(info, textCol);
        grid.Children.Add(info);

        return WorkButton(item, callbacks, grid, card: false);
    }

    private static Button WorkButton(
        WorkItem item,
        WorkNavigationCallbacks callbacks,
        UIElement content,
        bool card,
        Grid? coverHost = null,
        Border? hoverOverlay = null)
    {
        var colors = ParkTheme.Current;
        var transparent = new SolidColorBrush(Windows.UI.Color.FromArgb(0, 0, 0, 0));
        var button = new Button
        {
            Content = content,
            HorizontalContentAlignment = HorizontalAlignment.Stretch,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            VerticalContentAlignment = VerticalAlignment.Stretch,
            Padding = new Thickness(card ? 6 : 0),
            CornerRadius = new CornerRadius(12),
            BorderThickness = new Thickness(card ? 0 : 1),
            BorderBrush = colors.OutlineVariant,
            Background = card ? transparent : colors.Card,
        };
        button.Resources["ButtonBackgroundPointerOver"] = card ? colors.ContainerHigh : colors.CardPointerOver;
        button.Resources["ButtonBackgroundPressed"] = card ? colors.ContainerHighest : colors.CardPressed;
        button.Resources["ButtonBorderBrushPointerOver"] = card ? transparent : colors.Outline;
        button.Resources["ButtonBorderBrushPressed"] = card ? transparent : colors.Outline;

        if (coverHost is not null && hoverOverlay is not null)
        {
            button.PointerEntered += (_, _) =>
            {
                hoverOverlay.Opacity = 1;
                coverHost.BorderBrush = colors.Outline;
            };
            button.PointerExited += (_, _) =>
            {
                hoverOverlay.Opacity = 0;
                coverHost.BorderBrush = colors.SubtleBorder;
            };
        }

        button.ContextFlyout = BuildContextMenu(button, item, callbacks);
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(button, item.Title);
        ToolTipService.SetToolTip(button, item.Title);
        button.Click += (_, _) =>
        {
            var control = InputKeyboardSource.GetKeyStateForCurrentThread(VirtualKey.Control);
            callbacks.OpenWork(item, control.HasFlag(CoreVirtualKeyStates.Down));
        };
        button.AddHandler(UIElement.PointerPressedEvent, new PointerEventHandler((_, e) =>
        {
            if (!e.GetCurrentPoint(button).Properties.IsMiddleButtonPressed) return;
            e.Handled = true;
            callbacks.OpenWork(item, true);
        }), true);
        return button;
    }

    public static async Task LoadCoverIntoImageAsync(SourceManifest? source, string url, Image targetImage, UIElement? placeholderToHide = null)
    {
        await PrivatePreview.LoadGate.WaitAsync();
        try
        {
            var bytes = await AppHost.Instance.Images.FetchImageBytesAsync(source, url);
            using var stream = new InMemoryRandomAccessStream();
            await stream.WriteAsync(bytes.AsBuffer());
            stream.Seek(0);

            var bmp = new BitmapImage();
            await bmp.SetSourceAsync(stream);
            targetImage.Source = bmp;
            if (placeholderToHide is not null)
                placeholderToHide.Visibility = Visibility.Collapsed;
        }
        catch
        {
            // Keep clean semantic icon placeholder on failure
        }
        finally
        {
            PrivatePreview.LoadGate.Release();
        }
    }

    internal static void BindCover(SourceManifest? source, string url, Image target, UIElement? placeholder = null, bool forced = false, int decodePixelWidth = 0) =>
        PrivatePreview.Bind(target, (_, ct) => AppHost.Instance.Images.FetchImageBytesAsync(source, url, ct: ct), forced, placeholder, decodePixelWidth: decodePixelWidth);

    private static MenuFlyout BuildContextMenu(Button anchor, WorkItem item, WorkNavigationCallbacks callbacks)
    {
        var menu = new MenuFlyout();

        var openTab = new MenuFlyoutItem
        {
            Text = L.Tr("在新标签页中打开"),
            Icon = new FontIcon { Glyph = "\uE8A7" },
        };
        openTab.Click += (_, _) => callbacks.OpenWork(item, true);
        menu.Items.Add(openTab);

        var openWin = new MenuFlyoutItem
        {
            Text = L.Tr("在独立窗口中打开"),
            Icon = new FontIcon { Glyph = "\uE78B" },
        };
        openWin.Click += (_, _) => callbacks.OpenInNewWindow(item);
        menu.Items.Add(openWin);

        menu.Items.Add(new MenuFlyoutSeparator());

        bool isFavorite = false;
        var favItem = new MenuFlyoutItem
        {
            Text = L.Tr("收藏"),
            Icon = new FontIcon { Glyph = "\uE734" },
        };
        favItem.Click += async (_, _) =>
        {
            if (!favItem.IsEnabled) return;
            favItem.IsEnabled = false;
            try
            {
                var target = !isFavorite;
                await FavoriteCommand.ToggleAsync(anchor, item, callbacks, target);
                var nowFav = await AppHost.Instance.Library.IsFavoriteAsync(item.Source, item.Id);
                if (nowFav == target)
                {
                    MainWindow.OwnerOf(anchor)?.ShowToast(
                        L.Tr(nowFav ? "已收藏" : "已取消收藏"),
                        L.Tr("撤销"),
                        () => _ = AppHost.Instance.Library.SetFavoriteAsync(item, !nowFav));
                }
            }
            catch (Exception)
            {
                MainWindow.OwnerOf(anchor)?.ShowToast(L.Tr("操作失败，请重试"), severity: InfoBarSeverity.Error);
            }
            finally { favItem.IsEnabled = true; }
        };
        menu.Items.Add(favItem);

        var categories = new MenuFlyoutItem { Text = L.Tr("设置分类"), Visibility = Visibility.Collapsed };
        categories.Click += async (_, _) =>
        {
            if (anchor.XamlRoot is not { } root) return;
            try { await CategoryManagerDialog.EditFavoriteAsync(root, AppHost.Instance.Library, item); }
            catch { MainWindow.OwnerOf(anchor)?.ShowToast(L.Tr("操作失败，请重试"), severity: InfoBarSeverity.Error); }
        };
        menu.Items.Add(categories);

        var site = new MenuFlyoutItem { Text = L.Tr("原站互动"), Visibility = Visibility.Collapsed };
        site.Click += async (_, _) =>
        {
            if (anchor.XamlRoot is { } root) await SiteInteractionDialog.ShowAsync(root, item);
        };
        menu.Items.Add(site);

        int revision = 0;
        menu.Opening += async (_, _) =>
        {
            var opening = ++revision;
            site.Visibility = AppHost.Instance.Sources.GetSource(item.Source) is { Enabled: true, Manifest.Capabilities.Interaction: true }
                ? Visibility.Visible : Visibility.Collapsed;
            favItem.IsEnabled = false;
            categories.Visibility = Visibility.Collapsed;
            try
            {
                var current = await AppHost.Instance.Library.IsFavoriteAsync(item.Source, item.Id);
                if (opening != revision) return;
                isFavorite = current;
                favItem.Text = L.Tr(current ? "取消收藏" : "收藏");
                categories.Visibility = current ? Visibility.Visible : Visibility.Collapsed;
                favItem.IsEnabled = true;
            }
            catch { if (opening == revision) favItem.Text = L.Tr("加载失败"); }
        };
        menu.Closed += (_, _) => revision++;

        foreach (bool author in new[] { false, true })
        {
            var action = new MenuFlyoutItem { Text = L.Tr(author ? "屏蔽作者" : "屏蔽作品") };
            action.Click += async (_, _) =>
            {
                if (anchor.XamlRoot is not { } root || !action.IsEnabled) return;
                action.IsEnabled = false;
                try
                {
                    string? selected = null;
                    if (author)
                    {
                        var authors = Park.Core.Filtering.BlockRuleEngine.AuthorsOf(item);
                        if (authors.Count == 0)
                        {
                            var detail = await AppHost.Instance.Sources.FetchDetailAsync(item.Source, item.Id, item);
                            authors = Park.Core.Filtering.BlockRuleEngine.AuthorsOf(detail.Item, detail);
                        }
                        if (authors.Count == 0)
                        {
                            MainWindow.OwnerOf(anchor)?.ShowToast(L.Tr("本站未提供作者信息"), severity: InfoBarSeverity.Warning);
                            return;
                        }
                        var picker = new ComboBox { ItemsSource = authors, SelectedIndex = 0, HorizontalAlignment = HorizontalAlignment.Stretch };
                        var prompt = new ContentDialog { XamlRoot = root, Title = action.Text, Content = picker, PrimaryButtonText = L.Tr("确定"), CloseButtonText = L.Tr("取消") };
                        if (await prompt.ShowAsync() != ContentDialogResult.Primary) return;
                        selected = (string)picker.SelectedItem;
                    }
                    await AppSettings.Instance.BlockIdentityAsync(item, selected);
                    var identityKey = author ? item.Source + ":" + selected!.ToLowerInvariant() : item.Uid;
                    var toastMsg = $"{L.Tr(author ? "已屏蔽作者" : "已屏蔽作品")} · {selected ?? item.Title}";
                    MainWindow.OwnerOf(anchor)?.ShowToast(
                        toastMsg,
                        L.Tr("撤销"),
                        () => _ = AppSettings.Instance.UnblockIdentityAsync(author, identityKey));
                }
                catch
                {
                    MainWindow.OwnerOf(anchor)?.ShowToast(L.Tr("操作失败，请重试"), severity: InfoBarSeverity.Error);
                }
                finally { action.IsEnabled = true; }
            };
            menu.Items.Add(action);
        }

        var copyId = new MenuFlyoutItem
        {
            Text = L.Tr("复制"),
            Icon = new FontIcon { Glyph = "\uE8C8" },
        };
        copyId.Click += (_, _) =>
        {
            var val = item.WorkCode ?? item.Title;
            var pkg = new DataPackage();
            pkg.SetText(val);
            Clipboard.SetContent(pkg);
            MainWindow.OwnerOf(anchor)?.ShowToast(L.Tr("已复制「{label}」", new Dictionary<string, object?> { ["label"] = val }));
        };
        menu.Items.Add(copyId);

        return menu;
    }
}
