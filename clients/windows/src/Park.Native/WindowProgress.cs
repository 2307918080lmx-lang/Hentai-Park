using Park.Native.Bindings;

namespace Park.Native;

/// <summary>拥有本窗口的请求。关窗先取消并等待在途调用返回，再释放最后的核心引用。</summary>
public sealed class WindowProgress : IAsyncDisposable
{
    private readonly ProgressStore store;
    private readonly CancellationTokenSource lifetime = new();
    private readonly HashSet<Task> pending = [];
    private readonly object gate = new();
    private Task? closing;

    public WindowProgress(string databaseFile)
    {
        store = ProgressStore.OpenWindowsDatabase(Path.GetFullPath(databaseFile));
    }

    public Task<ChapterProgress?> ReadAsync(ChapterKey key, CancellationToken cancellation = default) =>
        Run(_ => store.Read(key), cancellation);

    public Task<ProgressSnapshot> SnapshotAsync(CancellationToken cancellation = default) =>
        Run(store.Snapshot, cancellation);

    public Task<string> ExportVideoEpisodeAsync(ChapterKey key, string directory, CancellationToken cancellation) =>
        Run(request => store.ExportVideoEpisode(key, directory, request), cancellation);

    public Task ChooseEpisodeLineAsync(ChapterKey key, VideoLines lines, uint index) =>
        Run(_ => { store.ChooseVideoDownloadLine(key, lines, index); return true; }, CancellationToken.None);

    public Task<string> ImportComicAsync(string path, string directory, string chapterTitle, CancellationToken cancellation = default) =>
        Run(request => store.ImportWindowsComic(path, Path.GetFileName(path), directory, chapterTitle, request), cancellation);

    public Task<string[]> ExportComicAsync(string source, string work, string[] chapters, ComicFormat format,
        int pageLimit, string directory, string locale, CancellationToken cancellation = default) =>
        Run(request => store.ExportWindowsComic(source, work, chapters, format, pageLimit, directory, locale, request), cancellation);

    public Task<NovelNote[]> NovelWorkNotesAsync(string source, string work, CancellationToken ct) =>
        Run(_ => store.NovelWorkNotes(source, work), ct);

    public Task ChangeNovelNoteAsync(ChapterKey chapter, NovelNote entry, long? expectedTime, bool remove, CancellationToken ct) =>
        Run(_ => { store.ChangeNovelNote(chapter, entry, expectedTime, remove); return true; }, ct);

    public Task<string> LiveRecordingsAsync(CancellationToken ct)=>Run(_=>store.LiveRecordings(),ct);
    public Task<bool> DeleteRecordingAsync(string id,Func<string,bool> accepts,CancellationToken ct)=>
        Run(_=>{if(!accepts(store.LiveRecordings()))return false;ct.ThrowIfCancellationRequested();store.DeleteRecording(id);return true;},ct);
    public Task<string> DictionaryInventoryAsync(CancellationToken ct) => Run(_ => store.DictionaryInventory(), ct);
    public Task<TavernEntry[]> TavernCatalogAsync(CancellationToken ct) => Run(_ => store.TavernCatalog(), ct);
    public Task<string> SavedTavernBookAsync(string id,CancellationToken ct) =>
        Run(_ => store.TavernEditor(id,"lorebook",true).Content,ct);
    public Task<TavernEditor> SavedTavernCharacterAsync(string id,CancellationToken ct) =>
        Run(_ => store.TavernEditor(id,"character",true),ct);
    public Task<string> ImportTavernCardAsync(byte[] bytes,CancellationToken ct) => Run(_ => store.ImportTavernCard(bytes),ct);
    public Task<string> ImportTavernBookAsync(byte[] bytes,CancellationToken ct) => Run(_ => store.ImportTavernBook(bytes),ct);
    public Task ImportTavernFileAsync(byte[] bytes,CancellationToken ct) =>
        Run(_ => {store.ImportTavernFile(bytes);return true;},ct);
    public Task<TavernEditor> ReadEditableLoreAsync(string? id,bool privateMode,CancellationToken ct)=>
        Run(_=>store.TavernEditor(id,"lorebook",privateMode),ct);
    public Task<bool> WriteLoreDraftAsync(string key,string content,string? prior,Action<Action> authorize,CancellationToken ct)=>
        Run(_=>{bool wrote=false;authorize(()=>{ct.ThrowIfCancellationRequested();store.WriteTavernDraft(key,content,prior);wrote=true;});return wrote;},ct);
    public Task<string> PublishLoreAsync(string? id,string key,string content,bool privateMode,bool copy,Action<Action> authorize,CancellationToken ct)=>
        Run(_=>{string? saved=null;authorize(()=>{ct.ThrowIfCancellationRequested();saved=copy&&id!=null?store.CopyTavernCard(id,"lorebook",key,content,privateMode):store.SaveTavernCard(id,"lorebook",key,content,privateMode);});return saved??throw new InvalidOperationException("privacy_changed");},ct);
    public Task<TavernChat> OpenTemporaryTavernChatAsync(string id,CancellationToken ct) =>
        Run(_=>store.OpenTavernChat(id,true),ct);
    public Task<string> ApplySavedTavernChangeAsync(string id,Action<Action> authorize,Func<TavernChat,string> change,CancellationToken ct) =>
        Run(_=>{
            string? result=null;
            authorize(()=>{ct.ThrowIfCancellationRequested();using var chat=store.OpenTavernChat(id,false);result=change(chat);});
            return result??throw new InvalidOperationException("session_privacy_changed");
        },ct);
    public Task<string> ReadTavernSessionAsync(string id,CancellationToken ct) =>
        Run(_ => {using var chat=store.OpenTavernChat(id,true);return chat.Document();},ct);
    public Task<byte[]> ExportTavernSessionAsync(string id,CancellationToken ct) =>
        Run(_ => {using var chat=store.OpenTavernChat(id,true);return chat.ExportSession();},ct);
    public Task PinTavernAsync(string id,bool pinned,CancellationToken ct) =>
        Run(_ => {store.PinTavernResource(id,pinned);return true;},ct);
    public Task DeleteTavernAsync(string id,CancellationToken ct) =>
        Run(_ => {store.DeleteTavernResource(id);return true;},ct);
    public Task<byte[]?> DictionaryAsync(string source, string locale, CancellationToken ct) =>
        Run(_ => store.InstalledDictionary(source, locale), ct);
    public Task InstallDictionaryAsync(string source, string locale, byte[] bytes, CancellationToken ct) =>
        Run(_ => { store.InstallDictionary(source, locale, bytes); return true; }, ct);
    public Task RemoveDictionaryAsync(string source, string locale, CancellationToken ct) =>
        Run(_ => { store.RemoveDictionary(source, locale); return true; }, ct);

    public Task<string> FavoriteCardStatsAsync(CancellationToken ct) =>
        Run(_ => store.FavoriteCardStats(), ct);

    public Task<HostFavoriteCheck?> BeginFavoriteCheckAsync(long? category, string manifests, string downloadDirectory, CancellationToken ct) =>
        Run(_ => store.BeginHostFavoriteCheck(category, manifests, downloadDirectory), ct);

    public Task<string> ApplyFavoriteDetailAsync(HostFavoriteCheck batch, int index, string detail, CancellationToken ct) =>
        Run(request => batch.ApplyDetail((ulong)index, detail, request), ct);

    public Task RemoveHistoryAsync(HistoryPosition[] entries, CancellationToken ct) =>
        Run(_ => { store.RemoveHistoryPositions(entries); return true; }, ct);

    public Task NameCategoryAsync(long? id, string name, CancellationToken ct) =>
        Run(_ => { store.NameCategory(id, name); return true; }, ct);

    public Task<LibraryCategory[]> WorkCategoriesAsync(string source, string work, CancellationToken ct = default) =>
        Run(_ => store.LibraryCategories(source, work), ct);

    public Task EditDownloadCategoriesAsync(string source, string work, string chapter, long[] added, long[] removed, CancellationToken ct = default) =>
        Run(_ => { store.EditDownloadCategories(source, work, chapter, added, removed); return true; }, ct);

    public Task EditFavoriteCategoriesAsync(string source, string work, long[] added, long[] removed, CancellationToken ct = default) =>
        Run(_ => { store.EditFavoriteCategories(source, work, added, removed); return true; }, ct);

    public Task RemoveCategoryAsync(long id, CancellationToken ct) =>
        Run(_ => { store.RemoveCategory(id); return true; }, ct);

    public Task ReorderCategoriesAsync(long[] ids, CancellationToken ct) =>
        Run(_ => { store.ReorderCategories(ids); return true; }, ct);

    public Task<SimilarFavorite?> SimilarFavoriteAsync(string source, string id, string title, CancellationToken ct) =>
        Run(_ => store.SimilarFavorite(source, id, title), ct);

    public Task<string> SaveSubscriptionAsync(string source, string dimension, string target, string label, CancellationToken ct) =>
        Run(_ => store.SaveHostSubscription(source, dimension, target, label), ct);

    public Task<bool> CheckSubscriptionAsync(string id, long hours, bool force, SubscriptionReader reader, CancellationToken ct) =>
        Run(request => store.CheckHostSubscription(id, hours, force, reader, request), ct);

    public Task<string> SubscriptionUpdatesAsync(CancellationToken ct) => Run(_ => store.SubscriptionUpdates(), ct);
    public Task<string[]> KeywordsAsync(string[] scope,KeywordHistoryEdit edit,CancellationToken ct,Action<Action>? guard=null) =>
        Run(_=>{if(guard is null)return store.KeywordHistory(scope,edit);string[] result=[];
            guard(()=>result=store.KeywordHistory(scope,edit));return result;},ct);
    public Task<string> SubscriptionTargetsAsync(CancellationToken ct) => Run(_ => store.SubscriptionTargets(), ct);
    public Task<string> SubscriptionEventsAsync(long? time, string key, CancellationToken ct) =>
        Run(_ => store.SubscriptionEventPage(time, key, 101), ct);
    public Task ReadAllEventsAsync(CancellationToken ct) => Run(_ => {store.ReadAllSubscriptionEvents(); return true;}, ct);
    public Task MarkChaptersReadAsync(string source, string work, OfflineChapter[] chapters, bool read, CancellationToken ct) =>
        Run(_ => { store.MarkChaptersRead(source, work, chapters, read); return true; }, ct);
    public Task RemoveEventsAsync(string? key, CancellationToken ct) => Run(_ => {store.RemoveSubscriptionEvents(key); return true;}, ct);
    public Task<string?> SubscriptionPostTargetAsync(string key, string source, CancellationToken ct) =>
        Run(_ => store.SubscriptionPostTarget(key, source), ct);
    public Task<string> DueSubscriptionsAsync(CancellationToken ct) => Run(_ => store.DueHostSubscriptions(), ct);
    public Task<bool> EditSubscriptionAsync(string id, string source, string dimension, string target, string label, CancellationToken ct) =>
        Run(_ => store.EditHostSubscription(id, source, dimension, target, label), ct);
    public Task SetSubscriptionOptionAsync(string id,bool? check,bool? notify,CancellationToken ct) =>
        Run(_ => {store.SetSubscriptionOption(id,check,notify);return true;},ct);
    public Task RemoveSubscriptionAsync(string id, CancellationToken ct) => Run(_ => {store.RemoveSubscription(id); return true;}, ct);
    public Task ReadEventAsync(string id, CancellationToken ct) => Run(_ => {store.ReadSubscriptionEvent(id); return true;}, ct);

    public Task ClearStorageCacheAsync(string cacheDirectory, bool home, CancellationToken ct) =>
        Run(_ => { store.ClearStorageCache(cacheDirectory, home); return true; }, ct);

    public Task EditFavoritesAsync(FavoriteIdentity[] works, FavoriteEdit action, CancellationToken ct) =>
        Run(_ => { store.EditFavorites(works, action); return true; }, ct);

    public Task<bool> MigrateFavoriteAsync(string source, string id, string target, string detail,
        bool categories, bool progress, bool remove, CancellationToken ct) =>
        Run(_ => store.MigrateFavorite(source, id, target, detail, categories, progress, remove), ct);

    public Task<Changes> ChangesSinceAsync(long revision, CancellationToken cancellation = default) =>
        Run(_ => store.ChangesSince(revision), cancellation);

    public Task<ChapterProgress> TurnPageAsync(PageTurn turn, CancellationToken cancellation = default) =>
        Run(request => store.TurnPage(turn, request), cancellation);

    public Task<ChapterProgress> SavePositionAsync(MediaPosition position, CancellationToken cancellation = default) =>
        Run(request => store.SavePosition(position,request), cancellation);

    public Task<string> CreateBackupAsync(string directory,string timestamp,BackupScope scope,bool library,bool settings,bool sources,string registry,string? password,CancellationToken ct) =>
        Run(request=>store.CreateDesktopBackup(directory,timestamp,scope,library,settings,sources,registry,password,request),ct);
    public Task RestoreBackupAsync(string file,string registry,string? password,CancellationToken ct) =>
        Run(request=>{store.RestoreDesktopBackup(file,registry,password,request);return true;},ct);
    public Task<string?> AutomaticBackupAsync(string dir,string stamp,string registry,CancellationToken ct) =>
        Run(request=>store.AutomaticDesktopBackupIfDue(dir,stamp,registry,request),ct);

    private Task<T> Run<T>(Func<Request, T> action, CancellationToken token)
    {
        lock (gate)
        {
            ObjectDisposedException.ThrowIf(closing is not null, this);
            var task = Task.Run(() =>
            {
                using var linked = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token, token);
                using var request = new Request();
                using var registration = linked.Token.Register(request.Cancel);
                linked.Token.ThrowIfCancellationRequested();
                try
                {
                    var result = action(request);
                    linked.Token.ThrowIfCancellationRequested();
                    return result;
                }
                catch (StorageException.Cancelled) when (linked.IsCancellationRequested)
                {
                    throw new OperationCanceledException(linked.Token);
                }
            });
            pending.Add(task);
            _ = task.ContinueWith(completed => { lock (gate) pending.Remove(completed); },
                CancellationToken.None, TaskContinuationOptions.ExecuteSynchronously, TaskScheduler.Default);
            return task;
        }
    }

    public ValueTask DisposeAsync()
    {
        lock (gate)
        {
            closing ??= CloseAsync(pending.ToArray());
            return new ValueTask(closing);
        }
    }

    private async Task CloseAsync(Task[] calls)
    {
        lifetime.Cancel();
        try { await Task.WhenAll(calls).ConfigureAwait(false); }
        catch (Exception) { /* 原始调用者仍可观察每项任务的错误。 */ }
        finally { store.Dispose(); lifetime.Dispose(); }
    }
}
