using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Models;
using Windows.UI.ViewManagement;

namespace Park.App.Controls;

/// <summary>
/// Shared cover aspect-ratio locking, responsive grid column calculation,
/// fluid item-width sizing, and aspect-matched shelf skeleton builders
/// aligned with Android ParkKit.kt (siteGridAspect / adaptiveGridColumns).
/// </summary>
public static class CoverLayoutHelper
{
    public const double PortraitAspect = 0.7;
    public const double LandscapeAspect = 16.0 / 9.0;
    public const double ShortVideoAspect = 9.0 / 16.0;

    public static double DefaultAspect(string? mediaKind, string? category = null)
    {
        if (category is "shortvideo" or "aiDrama") return ShortVideoAspect;
        if (category == "live" || mediaKind is "video" or "voice" or "article") return LandscapeAspect;
        return PortraitAspect;
    }

    public static double ComputeBatchAspect(
        IEnumerable<WorkItem> batch,
        string? fallbackKind = null,
        string? fallbackCategory = null)
    {
        var list = batch as IList<WorkItem> ?? batch.ToList();
        var first = list.FirstOrDefault();
        if (fallbackKind == "novel" || first?.MediaKind == "novel" || fallbackCategory == "novel" || first?.Category == "novel")
            return PortraitAspect;

        var aspects = new List<double>();
        foreach (var item in list)
        {
            if (item.CoverAspect is double a && double.IsFinite(a) && a > 0.0)
                aspects.Add(a);
        }

        if (aspects.Count == 0)
            return DefaultAspect(fallbackKind ?? first?.MediaKind, fallbackCategory ?? first?.Category);

        aspects.Sort();
        return Math.Clamp(aspects[aspects.Count / 2], 0.5, 1.9);
    }

    public static double ItemAspect(WorkItem item, string? fallbackCategory = null)
    {
        if (item.MediaKind == "novel" || item.Category == "novel" || fallbackCategory == "novel")
            return PortraitAspect;
        if (item.CoverAspect is double a && double.IsFinite(a) && a > 0.0)
            return Math.Clamp(a, 0.5, 1.9);
        return DefaultAspect(item.MediaKind, string.IsNullOrEmpty(item.Category) ? fallbackCategory : item.Category);
    }

    public static double TextScaleFactor()
    {
        try { return Math.Clamp(new UISettings().TextScaleFactor, 1.0, 1.5); }
        catch { return 1.0; }
    }

    public static int ComputeGridColumns(double availableWidth, double aspectRatio, int? fixedColumns = null)
    {
        var fixedCol = fixedColumns ?? AppSettings.Instance.GridColumns;
        if (fixedCol > 0) return Math.Clamp(fixedCol, 1, 10);

        var width = availableWidth > 100 ? availableWidth : 1120;
        var effective = width / TextScaleFactor();
        var landscape = aspectRatio > 1.0;

        if (landscape)
        {
            return effective switch
            {
                >= 1360 => 5,
                >= 1020 => 4,
                >= 680 => 3,
                _ => 2,
            };
        }

        return effective switch
        {
            >= 1520 => 8,
            >= 1300 => 7,
            >= 1100 => 6,
            >= 900 => 5,
            >= 680 => 4,
            >= 460 => 3,
            _ => 2,
        };
    }

    public static double ComputeFluidItemWidth(double availableWidth, int columns, double spacing = 10)
    {
        var cols = Math.Max(1, columns);
        if (availableWidth <= 100) return 186;
        return Math.Max(96, Math.Floor((availableWidth - spacing * (cols - 1)) / cols));
    }

    public static double ComputeShelfCardWidth(double availableWidth, double aspectRatio, double spacing = 10)
    {
        var width = availableWidth > 160 ? availableWidth : 1120;
        var cols = ComputeGridColumns(width, aspectRatio);
        // Slightly peek next card on horizontal shelves so scrollability is visually obvious.
        var cardWidth = Math.Floor((width - spacing * cols) / (cols + 0.18));
        var minW = aspectRatio > 1.0 ? 210.0 : 148.0;
        var maxW = aspectRatio > 1.0 ? 320.0 : 220.0;
        return Math.Clamp(cardWidth, minW, maxW);
    }

    public static double EstimatedShelfHeight(double cardWidth, double aspectRatio, bool isLive)
    {
        var coverHeight = Math.Round(cardWidth / Math.Clamp(aspectRatio, 0.5, 1.9));
        var textHeight = isLive ? 14 : Math.Ceiling(70 * TextScaleFactor());
        return coverHeight + textHeight;
    }

    public static FrameworkElement BuildShelfSkeletonRow(double availableWidth, double aspectRatio, bool isLive)
    {
        var c = ParkTheme.Current;
        var width = availableWidth > 160 ? availableWidth : 1120;
        var cardWidth = ComputeShelfCardWidth(width, aspectRatio);
        var coverHeight = Math.Round(cardWidth / Math.Clamp(aspectRatio, 0.5, 1.9));
        var count = Math.Clamp((int)Math.Ceiling(width / (cardWidth + 10)), 2, 8);

        var row = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 10,
            Padding = new Thickness(0, 2, 0, 6),
        };

        for (var i = 0; i < count; i++)
        {
            var card = new StackPanel { Width = cardWidth, Spacing = 7, Padding = new Thickness(6) };
            card.Children.Add(new Border
            {
                Width = cardWidth - 12,
                Height = coverHeight,
                CornerRadius = new CornerRadius(10),
                Background = c.ContainerHigh,
                BorderBrush = c.SubtleBorder,
                BorderThickness = new Thickness(1),
                Opacity = 0.72,
            });
            if (!isLive)
            {
                card.Children.Add(new Border
                {
                    Height = 13,
                    Width = Math.Max(48, (cardWidth - 12) * 0.86),
                    HorizontalAlignment = HorizontalAlignment.Left,
                    CornerRadius = new CornerRadius(4),
                    Background = c.ContainerHigh,
                    Opacity = 0.62,
                });
                card.Children.Add(new Border
                {
                    Height = 11,
                    Width = Math.Max(36, (cardWidth - 12) * 0.56),
                    HorizontalAlignment = HorizontalAlignment.Left,
                    CornerRadius = new CornerRadius(4),
                    Background = c.ContainerHigh,
                    Opacity = 0.45,
                });
            }
            row.Children.Add(card);
        }

        return new Border
        {
            MinHeight = EstimatedShelfHeight(cardWidth, aspectRatio, isLive),
            Child = row,
        };
    }

    /// <summary>
    /// Configures a GridView's ItemsWrapGrid to maintain fluid edge-to-edge columns
    /// and updates existing card widths smoothly on viewport resize.
    /// </summary>
    public static void AttachResponsiveGridSizing(
        GridView gridView,
        Func<double> getAspectRatio,
        Action<double>? onItemWidthChanged = null,
        double spacing = 8)
    {
        double lastWidth = -1;
        int lastCols = -1;

        void UpdateLayoutSizing()
        {
            if (!gridView.IsLoaded || gridView.ActualWidth <= 32) return;
            var innerWidth = gridView.ActualWidth - gridView.Padding.Left - gridView.Padding.Right - 14;
            if (innerWidth <= 80) return;

            var aspect = getAspectRatio();
            var cols = ComputeGridColumns(innerWidth, aspect);
            var itemWidth = ComputeFluidItemWidth(innerWidth, cols, spacing);

            if (gridView.ItemsPanelRoot is ItemsWrapGrid wrap)
            {
                wrap.MaximumRowsOrColumns = cols;
                wrap.ItemWidth = itemWidth;
            }

            if (Math.Abs(itemWidth - lastWidth) > 0.5 || cols != lastCols)
            {
                lastWidth = itemWidth;
                lastCols = cols;
                foreach (var item in gridView.Items)
                {
                    if (item is FrameworkElement el) el.Width = Math.Max(80, itemWidth - spacing);
                }
                onItemWidthChanged?.Invoke(Math.Max(80, itemWidth - spacing));
            }
        }

        gridView.SizeChanged += (_, _) => UpdateLayoutSizing();
        gridView.Loaded += (_, _) =>
        {
            gridView.DispatcherQueue.TryEnqueue(UpdateLayoutSizing);
        };
        gridView.LayoutUpdated += (_, _) =>
        {
            if (gridView.ItemsPanelRoot is ItemsWrapGrid wrap && double.IsNaN(wrap.ItemWidth))
                UpdateLayoutSizing();
        };
    }
}
