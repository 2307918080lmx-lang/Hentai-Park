using System.Text.Json;
using Park.Core.Configuration;
using Park.Core.Diagnostics;
using Park.Core.Filtering;
using Park.Core.Lifecycle;
using Park.Core.Models;
using Park.Core.Localization;
using Park.Engine.Images;
using Park.Engine.Network;
using Park.Engine.Runtime;
using Park.Engine.Sources;
using Park.Library;

namespace Park.App.Services;

public sealed class AppHost
{
    public static AppHost Instance { get; } = new();

    public ParkDatabase Database { get; private set; } = null!;
    public LibraryStore Library { get; private set; } = null!;
    public Park.Native.LiveCaptureManager LiveCaptures {get;}=new();
    public BackupService Backups { get; private set; } = null!;
    public DownloadCoordinator Downloads { get; private set; } = null!;
    public SourceCookieStore Cookies { get; private set; } = null!;
    public ParkHttpService Http { get; private set; } = null!;
    public ImagePipeline Images { get; private set; } = null!;
    public WebViewJsEngine JsEngine { get; private set; } = null!;
    public SourceManager Sources { get; private set; } = null!;
    public SubscriptionChecks Subscriptions { get; private set; } = null!;
    public WindowsNotifications Notifications { get; private set; } = null!;
    public TavernModelService TavernModels { get; private set; } = null!;
    public DesktopShutdown Shutdown { get; private set; } = null!;

    public BlockRuleEngine CurrentBlockEngine { get; private set; } = new([]);

    private bool _initialized;

    public async Task InitializeAsync()
    {
        if (_initialized) return;
        AppPaths.EnsureDirectories();

        // 必须在核心重放备份事务与读取站点文件前交付当前用户的密钥。
        await Park.Engine.Security.SecretVault.InitializeStorageAsync();
        Database = new ParkDatabase();
        await Database.InitializeAsync();
        await AppLog.Instance.InitializeAsync();
        await AppSettings.Instance.LoadAsync();
        L.Initialize(AppSettings.Instance.Language);
        RebuildBlockEngine();

        AppSettings.Instance.Changed += (domain, key) =>
        {
            if (key == "language")
                L.SetLocale(AppSettings.Instance.Language);
            if (domain == SettingsDomain.Filter)
                RebuildBlockEngine();
        };

        Library = new LibraryStore(Database);

        Downloads = new DownloadCoordinator(Database);
        Cookies = new SourceCookieStore();
        await Cookies.LoadAllAsync();

        Http = new ParkHttpService(Cookies);

        JsEngine = new WebViewJsEngine(
            Http,
            Cookies,
            onPersist: (key, storeObj, flush) => Sources.HandleRuntimePersistAsync(key, storeObj, flush));

        Sources = new SourceManager(JsEngine, Http, Cookies);
        // 图片默认请求头和解密参数只存在于插件真实清单，静态站点索引不包含这些字段。
        Images = new ImagePipeline(Http, Sources.ReadImageManifestAsync);
        Images.BrowserImage = (source, uri, headers, ct) =>
            JsEngine.ReadBrowserImageAsync(source, uri, headers, Sources.HostWindowHandle, ct);
        await Sources.InitializeAsync();
        Notifications = new WindowsNotifications();
        TavernModels = new TavernModelService();
        Subscriptions = new SubscriptionChecks(Database, Sources);
        Subscriptions.ExplicitChanged += Notifications.ShowSubscriptionUpdate;
        Subscriptions.Start();
        Backups = new BackupService(Library,Sources.BackupRegistry,
            async () => {
                await LiveCaptures.SuspendAsync();
                await Subscriptions.StopAsync();
                await JsEngine.SuspendAsync();
                await Sources.WaitForWritesAsync();
            }, () => {
                JsEngine.Resume();
                LiveCaptures.Resume();
                Subscriptions.Start();
            },async () => {
                await Cookies.LoadAllAsync();
                await Sources.ReloadStateAsync();
                L.SetLocale(AppSettings.Instance.Language);
                RebuildBlockEngine();
            },Sources.WaitForWritesAsync);

        Downloads.ExecuteAdapter = ExecuteComicDownloadAsync;
        Downloads.ResolveGame = async (key, token) =>
        {
            using var menu = await Sources.GameMenuAsync(key.Source,key.Work,token);
            return await Sources.ResolveGameAsync(menu,key.Edition,key.Channel,null,token);
        };
        await Downloads.LoadFromDatabaseAsync();

        Shutdown = new DesktopShutdown(
            prepare: async () =>
            {
                await LiveCaptures.SuspendAsync();
                await Downloads.SuspendAllAsync();
                await Backups.SuspendAsync();
                await Subscriptions.StopAsync();
                await JsEngine.SuspendAsync();
            },
            detach: () => Task.CompletedTask,
            flush: async () =>
            {
                await Library.FlushAsync();
                await AppSettings.Instance.FlushAsync();
            },
            stop: async () =>
            {
                await JsEngine.DisposeAsync();
                Notifications.Dispose();
                TavernModels.Dispose();
                Downloads.CloseGameStore();
                Http.Dispose();
                await Database.DisposeAsync();
            },
            resume: () =>
            {
                JsEngine.Resume();
                Subscriptions.Start();
                LiveCaptures.Resume();
                Backups.Resume();
                Downloads.ResumeAll();
                return Task.CompletedTask;
            });

        _initialized = true;
        AppLog.Instance.Record(new Dictionary<string, object?>
        {
            ["event"] = "startup",
            ["stage"] = "complete",
            ["outcome"] = "ready",
        });
    }

    private void RebuildBlockEngine()
    {
        var settings = AppSettings.Instance;
        CurrentBlockEngine = new BlockRuleEngine(settings.BlockedTags, works: settings.BlockedIdentities(false), authors: settings.BlockedIdentities(true));
    }

    private async Task ExecuteComicDownloadAsync(DownloadTaskItem task, int pageConcurrency, CancellationToken ct)
    {
        Directory.CreateDirectory(task.DirectoryPath);
        var src = Sources.GetSource(task.Work.Source)?.Manifest;
        var pages = await Sources.FetchChapterPagesAsync(task.Work.Source, task.Work.Id, task.ChapterId, ct);
        if (pages.Count == 0) throw new InvalidDataException();
        var extensions = await Task.Run(() => DownloadImage.Resume(task.DirectoryPath, pages.Count, ct), ct);
        // 旧版断点文件没有变换标记；仅在下载路径重新按声明生成，不猜测已有离线图像的顺序。
        var missing = pages.Where(page => ImagePipeline.NeedsComicPageTransform(page) || extensions[page.Index] == null).ToArray();
        task.TotalUnits = pages.Count;
        task.CompletedUnits = pages.Count - missing.Length;
        Downloads.NotifyProgress();

        // Atomic pending.json before page downloads, published to pages.json upon full completion per DEVELOPMENT.md
        var pendingPath = Path.Combine(task.DirectoryPath, "pending.json");
        await AppPaths.WriteTextAtomicAsync(pendingPath, JsonSerializer.Serialize(new { total = pages.Count }), ct);

        using var sem = new SemaphoreSlim(pageConcurrency, pageConcurrency);
        using var linkedCts = CancellationTokenSource.CreateLinkedTokenSource(ct);

        var workers = missing.Select(async page =>
        {
            await sem.WaitAsync(linkedCts.Token);
            try
            {
                var bytes = await Images.FetchComicPageAsync(src, page, linkedCts.Token,
                    (retry, token) => Sources.ResolveComicPageAsync(task.Work.Source, task.Work.Id, task.ChapterId, page, retry, token));
                var extension = DownloadImage.Extension(bytes) ?? ".img";
                var path = DownloadImage.PagePath(task.DirectoryPath, page.Index, extension);
                await AppPaths.WriteFileAtomicAsync(path, bytes, linkedCts.Token);
                extensions[page.Index] = extension;
                task.MarkUnitCompleted();
                Downloads.NotifyProgress();
            }
            catch
            {
                // Cancel sibling page downloads immediately on first page failure per DEVELOPMENT.md
                await linkedCts.CancelAsync();
                throw;
            }
            finally
            {
                sem.Release();
            }
        });

        await Task.WhenAll(workers);

        var pagesPath = Path.Combine(task.DirectoryPath, "pages.json");
        await AppPaths.WriteTextAtomicAsync(pagesPath, JsonSerializer.Serialize(new { count = pages.Count, completed = true, extensions }), ct);
        if (File.Exists(pendingPath)) File.Delete(pendingPath);
    }
}
