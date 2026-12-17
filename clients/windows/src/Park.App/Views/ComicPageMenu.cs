using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.ApplicationModel.DataTransfer;
using Park.App.Interop;
using Park.App.Shell;
using Park.Core.Localization;
using Park.Core.Models;
using Windows.Graphics.Imaging;
using Windows.Storage;
using Windows.Storage.Pickers;
using Windows.Storage.Streams;
using WinRT.Interop;

namespace Park.App.Views;

internal static class ComicPageMenu
{
    internal static MenuFlyout Create(ChapterPage page, IReadOnlyList<ChapterPage> pages,
        FrameworkElement reader, MainWindow window, Func<ChapterPage, Task<IRandomAccessStream>> open,
        CancellationToken token, Action<string> feedback)
    {
        string title = L.Tr("第 {value0} 页", new Dictionary<string, object?> { ["value0"] = page.Index + 1 });
        var menu = new MenuFlyout();
        menu.Items.Add(new MenuFlyoutItem { Text = title, IsEnabled = false });
        var copy = new MenuFlyoutItem { Text = L.Tr("复制图片") };
        copy.Click += async (_, _) => await CopyAsync([page], open, token, feedback);
        menu.Items.Add(copy);
        if (pages.Count > 1)
        {
            var batch = new MenuFlyoutItem { Text = L.Tr("批量复制") };
            batch.Click += async (_, _) =>
            {
                if (reader.XamlRoot is not { } root || token.IsCancellationRequested) return;
                try
                {
                    var selected = await SelectPagesAsync(root, pages, page);
                    if (selected.Count > 0 && !token.IsCancellationRequested)
                        await CopyAsync(selected, open, token, feedback);
                }
                catch (Exception) when (token.IsCancellationRequested) { }
                catch (Exception) { feedback(L.Tr("复制失败，请重试")); }
            };
            menu.Items.Add(batch);
        }
        foreach (bool share in new[] { false, true })
        {
            var item = new MenuFlyoutItem { Text = L.Tr(share ? "分享图片" : "另存为副本") };
            item.Click += async (_, _) =>
            {
                try
                {
                    using var original = await open(page);
                    var decoder = await BitmapDecoder.CreateAsync(original).AsTask(token);
                    var extension = decoder.DecoderInformation.FileExtensions.First();
                    original.Seek(0);
                    string name = $"page-{page.Index + 1:D4}{extension}";
                    if (share)
                    {
                        var file = await StreamedFileAsync(name, await SnapshotAsync(original, token), token);
                        token.ThrowIfCancellationRequested();
                        window.ShareFile(file);
                    }
                    else
                    {
                        var picker = new FileSavePicker { SuggestedFileName = name, SuggestedStartLocation = PickerLocationId.PicturesLibrary };
                        InitializeWithWindow.Initialize(picker, NativeWindowHelper.GetHwnd(window));
                        picker.FileTypeChoices.Add(decoder.DecoderInformation.FriendlyName, [extension]);
                        var target = await picker.PickSaveFileAsync();
                        if (target is null || token.IsCancellationRequested) return;
                        using var transaction = await target.OpenTransactedWriteAsync();
                        transaction.Stream.Size = 0;
                        await RandomAccessStream.CopyAsync(original, transaction.Stream).AsTask(token);
                        await transaction.Stream.FlushAsync().AsTask(token);
                        await transaction.CommitAsync();
                    }
                }
                catch (Exception) when (token.IsCancellationRequested) { }
                catch (Exception) { feedback(L.Tr("操作失败，请重试")); }
            };
            menu.Items.Add(item);
        }
        return menu;
    }

    static async Task<List<ChapterPage>> SelectPagesAsync(XamlRoot root, IReadOnlyList<ChapterPage> pages, ChapterPage current)
    {
        var labels = pages.Select(p => L.Tr("第 {value0} 页",
            new Dictionary<string, object?> { ["value0"] = p.Index + 1 })).ToArray();
        var list = new ListView
        {
            SelectionMode = ListViewSelectionMode.Multiple, ItemsSource = labels,
            Height = Math.Clamp(root.Size.Height - 320, 100, 420),
        };
        var toggle = new Button { Content = L.Tr("全选") };
        var content = new StackPanel { Spacing = 8 };
        content.Children.Add(toggle);
        content.Children.Add(list);
        var dialog = new ContentDialog
        {
            XamlRoot = root, Title = L.Tr("批量复制"), Content = content,
            PrimaryButtonText = L.Tr("复制"), CloseButtonText = L.Tr("取消"),
        };
        toggle.Click += (_, _) =>
        {
            if (list.SelectedItems.Count == pages.Count) list.SelectedItems.Clear();
            else list.SelectAll();
        };
        list.SelectionChanged += (_, _) =>
        {
            int count = list.SelectedItems.Count;
            dialog.IsPrimaryButtonEnabled = count > 0;
            dialog.PrimaryButtonText = $"{L.Tr("复制")} ({count})";
            toggle.Content = count == pages.Count ? L.Tr("取消选择") : L.Tr("全选");
        };
        list.SelectedIndex = current.Index;
        dialog.Opened += (_, _) => list.ScrollIntoView(list.SelectedItem);
        if (await dialog.ShowAsync() != ContentDialogResult.Primary) return [];
        return list.SelectedRanges.OrderBy(range => range.FirstIndex)
            .SelectMany(range => Enumerable.Range(range.FirstIndex, (int)range.Length))
            .Select(index => pages[index]).ToList();
    }

    static async Task CopyAsync(IReadOnlyList<ChapterPage> pages, Func<ChapterPage, Task<IRandomAccessStream>> open,
        CancellationToken token, Action<string> feedback)
    {
        try
        {
            var package = new DataPackage { RequestedOperation = DataPackageOperation.Copy };
            var files = new List<IStorageItem>();
            ulong remaining = 128UL * 1024 * 1024;
            foreach (var page in pages)
            {
                token.ThrowIfCancellationRequested();
                if (pages.Count > 1) feedback($"{L.Tr("加载中…")} {files.Count + 1} / {pages.Count}");
                using var original = await open(page);
                if (original.Size == 0) throw new InvalidDataException();
                if (original.Size > remaining)
                {
                    feedback(L.Tr("媒体资源过大"));
                    return;
                }
                remaining -= original.Size;
                var decoder = await BitmapDecoder.CreateAsync(original).AsTask(token);
                original.Seek(0);
                if ((ulong)decoder.PixelWidth * decoder.PixelHeight > 40_000_000)
                {
                    feedback(L.Tr("媒体资源过大"));
                    return;
                }
                var source = await SnapshotAsync(original, token);
                if (pages.Count == 1)
                    package.SetBitmap(RandomAccessStreamReference.CreateFromStream(source));
                else
                {
                    var name = $"page-{page.Index + 1:D4}{decoder.DecoderInformation.FileExtensions.First()}";
                    files.Add(await StreamedFileAsync(name, source, token));
                }
            }
            if (files.Count > 0) package.SetStorageItems(files, true);
            token.ThrowIfCancellationRequested();
            if (!Clipboard.SetContentWithOptions(package,
                new ClipboardContentOptions { IsAllowedInHistory = false, IsRoamable = false }))
                throw new IOException();
            feedback(L.Tr("已复制"));
        }
        catch (Exception) when (token.IsCancellationRequested) { }
        catch (Exception) { feedback(L.Tr("复制失败，请重试")); }
    }

    static async Task<InMemoryRandomAccessStream> SnapshotAsync(IRandomAccessStream original, CancellationToken token)
    {
        var source = new InMemoryRandomAccessStream();
        try
        {
            await RandomAccessStream.CopyAsync(original, source).AsTask(token);
            source.Seek(0);
            return source;
        }
        catch
        {
            source.Dispose();
            throw;
        }
    }

    static async Task<StorageFile> StreamedFileAsync(string name, InMemoryRandomAccessStream source, CancellationToken token)
    {
        // 系统可在阅读页关闭后请求流。保留只读数据源，由接收方按需打开。
        return await StorageFile.CreateStreamedFileAsync(name, async request =>
        {
            try
            {
                using var input = source.GetInputStreamAt(0);
                await RandomAccessStream.CopyAsync(input, request);
                await request.FlushAsync();
                request.Dispose();
            }
            catch { request.FailAndClose(StreamedFileFailureMode.Failed); }
        }, null).AsTask(token);
    }
}
