using System.Text.Json;
using System.Text.Json.Nodes;

namespace Park.Core.Configuration;

public enum SettingsDomain
{
    Appearance,
    Reader,
    Novel,
    ShortVideo,
    Video,
    Network,
    Privacy,
    Library,
    Subscriptions,
    Search,
    Filter,
    Maintenance,
}

public enum ReaderPageMode
{
    Vertical = 0,
    LeftToRight = 1,
    RightToLeft = 2,
}

public sealed class AppSettings
{
    public static AppSettings Instance { get; } = new();

    private static readonly IReadOnlyDictionary<SettingsDomain, HashSet<string>> DomainKeys =
        new Dictionary<SettingsDomain, HashSet<string>>
        {
            [SettingsDomain.Appearance] =
            [
                "themeMode", "seedColor", "useSystemAccent", "language", "refreshRate",
                "gridColumns", "albumColumns", "albumCollapsed", "desktopScale",
                "domainOrder", "homeCategories", "homeDimension", "homeMedia",
                "homeSources", "homeSourceOrder", "homeExpandedDomains", "homeHiddenSources",
            ],
            [SettingsDomain.Reader] =
            [
                "readerMode", "preloadPages", "keepScreenOn", "volumeKeyPaging",
                "tapToPage", "readerDual", "readerCoverSingle", "readerSplitWide",
                "readerCrop", "readerDim", "readerWarm", "readerGrayscale", "readerInvert",
                "readerTapLayout", "readerTapInvertH", "readerTapInvertV", "readerBackground",
                "readerShowPageNumber", "readerOrientation", "readerAnimate", "readerGap",
            ],
            [SettingsDomain.Novel] =
            [
                "novelAnimate", "novelAutoScroll", "novelBold", "novelBrightness",
                "novelDim", "novelFont", "novelFontSize", "novelIndent", "novelJustify",
                "novelKeepScreenOn", "novelLetterSpacing", "novelLineHeight", "novelMargin",
                "novelMode", "novelTwoColumn", "novelOrientation", "novelParagraphGap",
                "novelShowStatus", "novelSpeechRate", "novelTapToPage", "novelTheme", "novelVolumeKeys",
            ],
            [SettingsDomain.ShortVideo] = ["shortVideoPreloadCount", "shortVideoRetainedCount"],
            [SettingsDomain.Video] = ["danmakuArea", "voiceBackgroundPlayback"],
            [SettingsDomain.Network] =
            [
                "dataSavingMode", "proxy", "imageConcurrency", "cacheLimitMb",
                "downloadConcurrency", "downloadSiteConcurrency", "downloadTaskConcurrency",
                "downloadWifiOnly", "downloadDirectory", "pdfPagesPerFile",
            ],
            [SettingsDomain.Privacy] =
            [
                "blurCovers", "secureScreen", "incognito", "appLock", "appLockAfter",
                "adultConfirmed", "onboarded", "replyWithoutAsking",
            ],
            [SettingsDomain.Library] =
            [
                "askCategoryOnFavorite", "librarySort", "librarySortAsc",
                "libraryDisplay", "historyDisplay", "downloadDisplay",
                "libraryFilterDownloaded", "libraryFilterUnread", "libraryFilterSources",
                "libraryFilterKind", "badgeUnread", "badgeDownloaded", "badgeSource",
                "libraryUpdateHours", "lastLibraryUpdate", "updateOnlyMultiChapter",
                "updateSkipUnread", "updateSkipNotStarted", "autoDownloadNew", "deleteAfterRead",
            ],
            [SettingsDomain.Subscriptions] =
            [
                "subscriptionUpdateHours", "subscriptionNotifications", "subscriptionNotificationPreview",
                "tavernApiBase", "tavernModel", "tavernTemperature", "tavernMaxTokens",
            ],
            [SettingsDomain.Search] =
            [
                "rememberedFilters", "rankingSelection", "searchHistories", "tagDownloadReminders",
                "tagDownloadIgnoredSources", "aggregateExcluded", "autoTranslateContent",
                "translateEngine", "translateTargets",
            ],
            [SettingsDomain.Filter] =
            [
                "blockedTags", "blockedTagAliases", "blockPresets", "blockedWorks", "blockedAuthors",
            ],
            [SettingsDomain.Maintenance] =
            [
                "logMode", "autoSourceUpdates", "autoAppUpdates", "ignoredAppUpdate",
                "ignoredSourceUpdates", "lastSourceUpdate", "autoBackupHours",
                "autoBackupKeep", "lastAutoBackup", "closeToTray",
            ],
        };

    private readonly Lock _lock = new();
    private JsonObject _values = [];
    private long _privacyGeneration;
    public readonly record struct PlaybackHistoryScope(long Generation, bool Enabled);

    public PlaybackHistoryScope BeginPlaybackHistory()
    {
        lock (_lock) return new(_privacyGeneration, !Incognito);
    }

    public bool MaySavePlayback(PlaybackHistoryScope scope)
    {
        lock (_lock) return scope.Enabled && scope.Generation == _privacyGeneration && !Incognito;
    }

    public void CommitPlaybackIfAllowed(PlaybackHistoryScope scope, Action publish)
    {
        lock (_lock)
            if (MaySavePlayback(scope)) publish();
    }

    private static bool PrivateMode(JsonObject values) =>
        values["incognito"] is JsonValue node && node.TryGetValue<bool>(out var enabled) && enabled;

    // 恢复和加载设置也可能切换无痕模式；不让已打开的播放器取得新的保存许可。
    private void ReplaceValuesLocked(JsonObject values)
    {
        if (PrivateMode(values) != PrivateMode(_values)) _privacyGeneration++;
        _values = values;
    }
    private Task _pendingWrite = Task.CompletedTask;

    public const uint DefaultSeedColor = 0xFFC96442;

    public static IReadOnlyList<(uint Argb, string LabelKey)> PresetAccents { get; } =
    [
        (0xFFC96442, "陶土"),
        (0xFFB8862F, "琥珀"),
        (0xFF5F8A62, "青苔"),
        (0xFF4F6FB8, "靛蓝"),
        (0xFF8A5C9E, "梅紫"),
        (0xFFC25878, "樱粉"),
    ];

    public event Action<SettingsDomain, string>? Changed;
    public event Action? CoverPrivacyChanged;
    public event Action? HistoryPrivacyChanged;

    public bool FreshInstall { get; private set; }

    public async Task LoadAsync(CancellationToken ct = default)
    {
        AppPaths.EnsureDirectories();
        var path = AppPaths.SettingsFile;
        if (!File.Exists(path))
        {
            lock (_lock)
            {
                ReplaceValuesLocked([]);
                FreshInstall = true;
            }
            return;
        }

        var raw = await File.ReadAllTextAsync(path, ct).ConfigureAwait(false);
        JsonNode? parsed;
        try
        {
            parsed = JsonNode.Parse(raw);
        }
        catch (JsonException)
        {
            // Preserve damaged original file with unique name per DEVELOPMENT.md
            var backupCorrupt = $"{path}.corrupt.{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}";
            File.Copy(path, backupCorrupt, overwrite: false);
            throw;
        }

        lock (_lock)
        {
            ReplaceValuesLocked(parsed as JsonObject ?? []);
            FreshInstall = _values.Count == 0;
        }
    }

    public JsonObject? RememberedFilters(string scope)
    {
        lock (_lock)
            return (_values["rememberedFilters"] as JsonObject)?[scope]?.DeepClone() as JsonObject;
    }

    public bool AutoTranslateContent { get => GetBool("autoTranslateContent", false); set => Set("autoTranslateContent", value); }
    public bool TagDownloadReminders
    {
        get => GetBool("tagDownloadReminders", true);
        set
        {
            lock (_lock)
            {
                Set("tagDownloadReminders", value);
                if (value) SetNode("tagDownloadIgnoredSources", new JsonArray());
            }
        }
    }

    public bool ShouldRemindAboutDictionary(string site) =>
        TagDownloadReminders && !GetStringList("tagDownloadIgnoredSources").Contains(site, StringComparer.Ordinal);

    public void IgnoreDictionaryReminder(string site)
    {
        lock (_lock)
        {
            var ignored = GetStringList("tagDownloadIgnoredSources");
            if (ignored.Contains(site, StringComparer.Ordinal)) return;
            ignored.Add(site);
            SetNode("tagDownloadIgnoredSources", new JsonArray(ignored.Select(value => JsonValue.Create(value)).ToArray()));
        }
    }

    public bool AllowsGameReply(string source) => GetStringList("replyWithoutAsking").Contains(source, StringComparer.Ordinal);

    public void RememberGameReply(string source)
    {
        lock (_lock)
        {
            var allowed = GetStringList("replyWithoutAsking");
            if (allowed.Contains(source, StringComparer.Ordinal)) return;
            allowed.Add(source);
            SetNode("replyWithoutAsking", new JsonArray(allowed.Select(value => JsonValue.Create(value)).ToArray()));
        }
    }

    public void RememberFilters(string scope, JsonObject? preset)
    {
        lock (_lock)
        {
            var all = (_values["rememberedFilters"]?.DeepClone() as JsonObject) ?? new JsonObject();
            if (preset is null) all.Remove(scope);
            else all[scope] = preset.DeepClone();
            SetNode("rememberedFilters", all);
        }
    }

    public string ThemeMode
    {
        get => GetString("themeMode", "dark");
        set => Set("themeMode", value);
    }

    public uint SeedColor
    {
        get => (uint)GetInt64("seedColor", DefaultSeedColor);
        set => Set("seedColor", (long)value);
    }

    public bool UseSystemAccent
    {
        get => GetBool("useSystemAccent", false);
        set => Set("useSystemAccent", value);
    }

    public string Language
    {
        get => GetString("language", string.Empty);
        set => Set("language", value);
    }

    public bool LibraryGrid
    {
        get => GetString("libraryDisplay", "grid") != "list";
        set => Set("libraryDisplay", value ? "grid" : "list");
    }

    public void MarkLibraryChecked() => Set("lastLibraryUpdate", DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());

    public bool HistoryGrid
    {
        get => GetString("historyDisplay", "list") == "grid";
        set => Set("historyDisplay", value ? "grid" : "list");
    }

    public int GridColumns
    {
        get => Math.Clamp(GetInt32("gridColumns", 0), 0, 10);
        set => Set("gridColumns", Math.Clamp(value, 0, 10));
    }

    public int AlbumColumns
    {
        get => Math.Clamp(GetInt32("albumColumns", 3), 1, 6);
        set => Set("albumColumns", Math.Clamp(value, 1, 6));
    }

    public bool AlbumCollapsed
    {
        get => GetBool("albumCollapsed", false);
        set => Set("albumCollapsed", value);
    }

    public string HomeDimension
    {
        get => GetString("homeDimension", "all");
        set => Set("homeDimension", value);
    }

    public string HomeMedia
    {
        get => GetString("homeMedia", "all");
        set => Set("homeMedia", value);
    }

    public ReaderPageMode ReaderMode
    {
        get => (ReaderPageMode)Math.Clamp(GetInt32("readerMode", 0), 0, 2);
        set => Set("readerMode", (int)value);
    }

    public string ReaderDual
    {
        get => GetString("readerDual", GetBool("readerDual", false) ? "always" : "off") switch
        {
            "always" => "always",
            "landscape" => "landscape",
            _ => "off",
        };
        set => Set("readerDual", value);
    }

    public bool ReaderCoverSingle
    {
        get => GetBool("readerCoverSingle", true);
        set => Set("readerCoverSingle", value);
    }

    public string ReaderBackground
    {
        get => GetString("readerBackground", "black");
        set => Set("readerBackground", value);
    }

    public bool ReaderShowPageNumber
    {
        get => GetBool("readerShowPageNumber", true);
        set => Set("readerShowPageNumber", value);
    }

    public bool ReaderGrayscale { get => GetBool("readerGrayscale", false); set => Set("readerGrayscale", value); }
    public bool ReaderCrop { get => GetBool("readerCrop", false); set => Set("readerCrop", value); }
    public bool ReaderSplitWide { get => GetBool("readerSplitWide", false); set => Set("readerSplitWide", value); }
    public bool ReaderInvert { get => GetBool("readerInvert", false); set => Set("readerInvert", value); }
    public bool TapToPage { get => GetBool("tapToPage", true); set => Set("tapToPage", value); }
    public bool KeepScreenOn { get => GetBool("keepScreenOn", true); set => Set("keepScreenOn", value); }
    public int ReaderTapLayout { get => Math.Clamp(GetInt32("readerTapLayout", 0), 0, 5); set => Set("readerTapLayout", Math.Clamp(value, 0, 5)); }
    public bool ReaderTapInvertH { get => GetBool("readerTapInvertH", false); set => Set("readerTapInvertH", value); }
    public bool ReaderTapInvertV { get => GetBool("readerTapInvertV", false); set => Set("readerTapInvertV", value); }
    public bool ReaderAnimate { get => GetBool("readerAnimate", true); set => Set("readerAnimate", value); }
    public string ReaderOrientation
    {
        get => GetString("readerOrientation", "auto") switch { "portrait" => "portrait", "landscape" => "landscape", _ => "auto" };
        set => Set("readerOrientation", value is "portrait" or "landscape" ? value : "auto");
    }
    public double ReaderGap { get => Math.Clamp(GetDouble("readerGap", 0), 0, 100); set => Set("readerGap", Math.Clamp(value, 0, 100)); }

    public double ReaderDim
    {
        get => Math.Clamp(GetDouble("readerDim", 0.0), 0.0, 0.75);
        set => Set("readerDim", Math.Clamp(value, 0.0, 0.75));
    }

    public double ReaderWarm
    {
        get => Math.Clamp(GetDouble("readerWarm", 0.0), 0.0, 0.6);
        set => Set("readerWarm", Math.Clamp(value, 0.0, 0.6));
    }

    public int NovelFontSize
    {
        get => Math.Clamp(GetInt32("novelFontSize", 18), 12, 42);
        set => Set("novelFontSize", Math.Clamp(value, 12, 42));
    }

    public string NovelFont
    {
        get => GetString("novelFont", "serif");
        set => Set("novelFont", value);
    }

    public double NovelLineHeight { get => Math.Clamp(GetDouble("novelLineHeight", 1.75), 1.2, 2.8); set => Set("novelLineHeight", Math.Clamp(value, 1.2, 2.8)); }
    public double NovelLetterSpacing { get => Math.Clamp(GetDouble("novelLetterSpacing", 0), 0, 4); set => Set("novelLetterSpacing", Math.Clamp(value, 0, 4)); }
    public double NovelMargin { get => Math.Clamp(GetDouble("novelMargin", 32), 8, 48); set => Set("novelMargin", Math.Clamp(value, 8, 48)); }
    public double NovelParagraphGap { get => Math.Clamp(GetDouble("novelParagraphGap", 14), 0, 36); set => Set("novelParagraphGap", Math.Clamp(value, 0, 36)); }
    public bool NovelBold { get => GetBool("novelBold", false); set => Set("novelBold", value); }
    public bool NovelJustify { get => GetBool("novelJustify", false); set => Set("novelJustify", value); }
    public bool NovelIndent { get => GetBool("novelIndent", true); set => Set("novelIndent", value); }

    public bool NovelKeepScreenOn { get => GetBool("novelKeepScreenOn", false); set => Set("novelKeepScreenOn", value); }

    public string NovelTheme
    {
        get => GetString("novelTheme", "paper");
        set => Set("novelTheme", value);
    }

    public bool NovelTwoColumn
    {
        get => GetBool("novelTwoColumn", true);
        set => Set("novelTwoColumn", value);
    }

    public bool RedactDiagnosticLog
    {
        get => GetString("logMode", "full") == "redacted";
        set => Set("logMode", value ? "redacted" : "full");
    }

    public string Proxy
    {
        get => GetString("proxy", string.Empty);
        set => Set("proxy", value.Trim());
    }

    public bool DataSavingMode
    {
        get => DataSavingLevel != "off";
        set => DataSavingLevel = value ? "standard" : "off";
    }

    public string DataSavingLevel
    {
        get => GetString("dataSavingMode", GetBool("dataSavingMode", false) ? "standard" : "off");
        set => Set("dataSavingMode", value is "standard" or "super" ? value : "off");
    }

    public int DownloadSiteConcurrency
    {
        get => Math.Clamp(GetInt32("downloadSiteConcurrency", 3), 1, 8);
        set => Set("downloadSiteConcurrency", Math.Clamp(value, 1, 8));
    }

    public int DownloadTaskConcurrency
    {
        get => Math.Clamp(GetInt32("downloadTaskConcurrency", 1), 1, 8);
        set => Set("downloadTaskConcurrency", Math.Clamp(value, 1, 8));
    }

    public int DownloadConcurrency
    {
        get => Math.Clamp(GetInt32("downloadConcurrency", 3), 1, 8);
        set => Set("downloadConcurrency", Math.Clamp(value, 1, 8));
    }

    public string DownloadDirectory
    {
        get => GetString("downloadDirectory", AppPaths.DefaultDownloadsDir);
        set => Set("downloadDirectory", value);
    }

    public int PdfPagesPerFile
    {
        get => GetInt32("pdfPagesPerFile", 300);
        set => Set("pdfPagesPerFile", value);
    }

    public bool BlurCovers
    {
        get => GetBool("blurCovers", false);
        set => Set("blurCovers", value);
    }

    public bool SecureScreen
    {
        get => GetBool("secureScreen", false);
        set => Set("secureScreen", value);
    }

    public bool Incognito
    {
        get => GetBool("incognito", false);
        set => Set("incognito", value);
    }

    public string LibrarySort { get => GetString("librarySort", "added"); set => Set("librarySort", value); }
    public bool LibrarySortAsc { get => GetBool("librarySortAsc", false); set => Set("librarySortAsc", value); }
    public bool LibraryFilterUnread { get => GetBool("libraryFilterUnread", false); set => Set("libraryFilterUnread", value); }
    public bool LibraryFilterDownloaded { get => GetBool("libraryFilterDownloaded", false); set => Set("libraryFilterDownloaded", value); }
    public string LibraryFilterKind { get => GetString("libraryFilterKind", "all"); set => Set("libraryFilterKind", value); }
    public IReadOnlyList<string> LibraryFilterSources
    {
        get => GetStringList("libraryFilterSources");
        set => SetNode("libraryFilterSources", new JsonArray(value.Select(v => JsonValue.Create(v)).ToArray()));
    }
    public bool BadgeUnread { get => GetBool("badgeUnread", true); set => Set("badgeUnread", value); }
    public bool BadgeDownloaded { get => GetBool("badgeDownloaded", true); set => Set("badgeDownloaded", value); }
    public bool BadgeSource { get => GetBool("badgeSource", true); set => Set("badgeSource", value); }

    public bool AppLock
    {
        get => GetBool("appLock", false);
        set => Set("appLock", value);
    }

    public int AppLockAfter
    {
        get => Math.Clamp(GetInt32("appLockAfter", 60), 0, 86400);
        set => Set("appLockAfter", Math.Clamp(value, 0, 86400));
    }

    public bool AdultConfirmed
    {
        get => GetBool("adultConfirmed", false);
        set => Set("adultConfirmed", value);
    }

    public bool Onboarded
    {
        get => GetBool("onboarded", false);
        set => Set("onboarded", value);
    }

    public bool CloseToTray
    {
        get => GetBool("closeToTray", false);
        set => Set("closeToTray", value);
    }

    public int AutoBackupHours
    {
        get => Math.Clamp(GetInt32("autoBackupHours", 24), 0, 720);
        set => Set("autoBackupHours", Math.Clamp(value, 0, 720));
    }

    public int AutoBackupKeep
    {
        get => Math.Clamp(GetInt32("autoBackupKeep", 3), 1, 50);
        set => Set("autoBackupKeep", Math.Clamp(value, 1, 50));
    }

    public long LastAutoBackup
    {
        get => GetInt64("lastAutoBackup", 0);
        set => Set("lastAutoBackup", value);
    }

    public int SubscriptionUpdateHours
    {
        get => GetInt32("subscriptionUpdateHours", 6);
        set => Set("subscriptionUpdateHours", Math.Max(0, value));
    }

    public bool SubscriptionNotifications
    {
        get => GetBool("subscriptionNotifications", false);
        set => Set("subscriptionNotifications", value);
    }

    public bool SubscriptionNotificationPreview
    {
        get => GetBool("subscriptionNotificationPreview", false);
        set => Set("subscriptionNotificationPreview", value);
    }

    public string TavernApiBase { get => GetString("tavernApiBase", "https://api.openai.com/v1"); set => Set("tavernApiBase", value.Trim()); }
    public string TavernModel { get => GetString("tavernModel", string.Empty); set => Set("tavernModel", value.Trim()); }
    public double TavernTemperature { get => Math.Clamp(GetDouble("tavernTemperature", 0.8), 0, 2); set => Set("tavernTemperature", Math.Clamp(value, 0, 2)); }
    public int TavernMaxTokens { get => Math.Clamp(GetInt32("tavernMaxTokens", 2048), 1, 32768); set => Set("tavernMaxTokens", Math.Clamp(value, 1, 32768)); }

    public Task AddBlockedTagAsync(string value)
    {
        lock (_lock)
        {
            var current = BlockedTags;
            if (!current.Contains(value, StringComparer.OrdinalIgnoreCase)) BlockedTags = [..current, value];
            return FlushAsync();
        }
    }

    public JsonObject BlockedIdentities(bool authors)
    {
        lock (_lock)
            return _values[authors ? "blockedAuthors" : "blockedWorks"]?.DeepClone() as JsonObject ?? [];
    }

    public Task BlockIdentityAsync(Park.Core.Models.WorkItem work, string? author = null)
    {
        lock (_lock)
        {
            var rules = BlockedIdentities(author is not null);
            if (author is null) rules[work.Uid] = work.Title;
            else
            {
                var identity = work.Source + ":" + author.ToLowerInvariant();
                var rule = rules[identity] as JsonObject;
                var works = rule?["works"] as JsonArray;
                var known = works?.Select(node => node?.GetValue<string>()).OfType<string>().ToHashSet(StringComparer.Ordinal) ?? [];
                known.Add(work.Uid);
                rules[identity] = new JsonObject { ["name"] = author, ["works"] = new JsonArray(known.Select(id => JsonValue.Create(id)).ToArray()) };
            }
            SetNode(author is null ? "blockedWorks" : "blockedAuthors", rules);
            return FlushAsync();
        }
    }

    public Task UnblockIdentityAsync(bool authors, string identity)
    {
        lock (_lock)
        {
            var rules = BlockedIdentities(authors);
            if (rules.Remove(identity)) SetNode(authors ? "blockedAuthors" : "blockedWorks", rules);
            return FlushAsync();
        }
    }

    public IReadOnlyList<string> BlockedTags
    {
        get => GetStringList("blockedTags");
        set
        {
            var arr = new JsonArray(value.Where(s => !string.IsNullOrWhiteSpace(s)).Distinct(StringComparer.OrdinalIgnoreCase).Select(s => JsonValue.Create(s)).ToArray());
            SetNode("blockedTags", arr);
        }
    }

    public IReadOnlyList<string> DomainOrder
    {
        get
        {
            var stored = GetStringList("domainOrder");
            if (stored.Count == 0) return PublicContract.DefaultDomainOrder;
            var result = stored.Where(d => PublicContract.Categories.Contains(d)).Distinct(StringComparer.Ordinal).ToList();
            foreach (var def in PublicContract.DefaultDomainOrder)
            {
                if (!result.Contains(def)) result.Add(def);
            }
            return result;
        }
        set => SetNode("domainOrder", new JsonArray(value.Select(v => JsonValue.Create(v)).ToArray()));
    }

    public IReadOnlyList<string> HomeCategories
    {
        get => GetStringList("homeCategories");
        set => SetNode("homeCategories", new JsonArray(value.Select(v => JsonValue.Create(v)).ToArray()));
    }

    public bool ShowsHomeWorks(string source) => !GetStringList("homeHiddenSources").Contains(source);
    public bool IsDomainExpanded(string domain) => GetStringList("homeExpandedDomains").Contains(domain);
    public void ShowHomeWorks(string source, bool visible) => ChangeMembership("homeHiddenSources", source, !visible);
    public void ExpandDomain(string domain, bool expanded) => ChangeMembership("homeExpandedDomains", domain, expanded);

    private void ChangeMembership(string setting, string key, bool include)
    {
        lock (_lock)
        {
            var values = GetStringList(setting);
            if (include == values.Contains(key)) return;
            if (include) values.Add(key);
            else values.RemoveAll(item => item == key);
            SetNode(setting, new JsonArray(values.Select(v => JsonValue.Create(v)).ToArray()));
        }
    }

    public IReadOnlyList<string> SourceOrder
    {
        get => GetStringList("homeSourceOrder");
        set => SetNode("homeSourceOrder", new JsonArray(value.Select(v => JsonValue.Create(v)).ToArray()));
    }

    private long editRevision;
    private readonly Dictionary<string,long> edited = new(StringComparer.Ordinal);

    // 延迟写盘、显式刷盘及恢复都在同一队列中，失败不阻止下一次重试。
    private Task QueueLocked(Func<Task> work)
    {
        var result=_pendingWrite.ContinueWith(_=>work(),CancellationToken.None,TaskContinuationOptions.None,TaskScheduler.Default).Unwrap();
        _pendingWrite=result.ContinueWith(_=>{},TaskScheduler.Default);
        return result;
    }

    private Task WriteCurrentAsync(CancellationToken ct)
    {
        string json;
        lock (_lock) json=_values.ToJsonString();
        return AppPaths.WriteTextAtomicAsync(AppPaths.SettingsFile,json,ct);
    }

    public Task FlushAsync(CancellationToken ct=default)
    {
        lock (_lock) return QueueLocked(()=>WriteCurrentAsync(ct));
    }

    public Task RestoreAsync(Func<Task> restore,CancellationToken ct=default)
    {
        lock (_lock)
        {
            var start=editRevision;
            return QueueLocked(async () => {
                await WriteCurrentAsync(ct).ConfigureAwait(false);
                await restore().ConfigureAwait(false);
                var contents=await File.ReadAllTextAsync(AppPaths.SettingsFile,CancellationToken.None).ConfigureAwait(false);
                var loaded=JsonNode.Parse(contents) as JsonObject ?? throw new JsonException();
                bool coversChanged,privacyChanged;
                lock (_lock)
                {
                    foreach(var (key,revision) in edited)
                        if(revision>start) loaded[key]=_values[key]?.DeepClone();
                    var oldCover=BlurCovers;
                    var oldPrivate=Incognito;
                    ReplaceValuesLocked(loaded);
                    coversChanged=oldCover!=BlurCovers;
                    privacyChanged=oldPrivate!=Incognito;
                    FreshInstall=false;
                }
                if(coversChanged)CoverPrivacyChanged?.Invoke();
                if(privacyChanged)HistoryPrivacyChanged?.Invoke();
            });
        }
    }

    public static SettingsDomain? DomainOf(string key)
    {
        foreach (var (domain, keys) in DomainKeys)
        {
            if (keys.Contains(key)) return domain;
        }
        return null;
    }

    private string GetString(string key, string fallback)
    {
        lock (_lock)
        {
            return _values[key] is JsonValue v && v.TryGetValue<string>(out var s) ? s : fallback;
        }
    }

    public string MetadataSearchDestination(string category)
    {
        lock (_lock)
            return _values["rankingSelection"] is JsonObject selection && selection["searchSources"] is JsonObject byCategory &&
                byCategory[category] is JsonValue value && value.TryGetValue<string>(out var source) ? source : "";
    }

    public bool AskCategoryOnFavorite => GetBool("askCategoryOnFavorite", false);

    private bool GetBool(string key, bool fallback)
    {
        lock (_lock)
        {
            return _values[key] is JsonValue v && v.TryGetValue<bool>(out var b) ? b : fallback;
        }
    }

    private int GetInt32(string key, int fallback)
    {
        lock (_lock)
        {
            return _values[key] is JsonValue v && v.TryGetValue<int>(out var i) ? i : fallback;
        }
    }

    private long GetInt64(string key, long fallback)
    {
        lock (_lock)
        {
            return _values[key] is JsonValue v && v.TryGetValue<long>(out var l) ? l : fallback;
        }
    }

    private double GetDouble(string key, double fallback)
    {
        lock (_lock)
        {
            return _values[key] is JsonValue v && v.TryGetValue<double>(out var d) ? d : fallback;
        }
    }

    private List<string> GetStringList(string key)
    {
        lock (_lock)
        {
            if (_values[key] is not JsonArray arr) return [];
            var res = new List<string>(arr.Count);
            foreach (var item in arr)
            {
                if (item is JsonValue v && v.TryGetValue<string>(out var s) && !string.IsNullOrWhiteSpace(s))
                    res.Add(s);
            }
            return res;
        }
    }

    private void Set<T>(string key, T value) => SetNode(key, JsonValue.Create(value));

    private void SetNode(string key, JsonNode? node)
    {
        SettingsDomain domain;
        lock (_lock)
        {
            if (JsonNode.DeepEquals(_values[key], node)) return;
            if (key == "incognito" && node is JsonValue flag && flag.TryGetValue<bool>(out var enabled) && enabled != PrivateMode(_values))
                _privacyGeneration++;
            _values[key] = node;
            domain = DomainOf(key) ?? SettingsDomain.Maintenance;
            edited[key]=++editRevision;
            _=QueueLocked(async () => {
                try {await WriteCurrentAsync(CancellationToken.None).ConfigureAwait(false);}
                catch(IOException) { /* 内存保留编辑；显式刷盘返回实际失败。 */ }
                catch(UnauthorizedAccessException) { }
            });
        }
        if(key=="blurCovers")CoverPrivacyChanged?.Invoke();
        if(key=="incognito")HistoryPrivacyChanged?.Invoke();
        Changed?.Invoke(domain, key);
    }
}
