package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.SystemClock
import uniffi.park_ffi.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OfflineLibrary(store: ProgressStore, prefs: ReaderPreferences, restored: () -> Unit) {
    var works by remember { mutableStateOf<List<LibraryWork>?>(null, referentialEqualityPolicy()) }
    var failure by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var homeDomain by rememberSaveable { mutableStateOf("") }
    var sourceRevision by remember { mutableIntStateOf(0) }
    val shelves = remember(store,prefs,sourceRevision) { HomeShelves() }
    var confirmHomeTranslation by rememberSaveable { mutableStateOf(false) }
    if (confirmHomeTranslation) PageTranslationSheet(prefs, shelves.translation, { confirmHomeTranslation=false }) { shelves.translation=it }
    var homeScopeSheet by rememberSaveable { mutableStateOf(false) }
    if (homeScopeSheet) HomeScopeSheet(prefs, homeDomain, { homeDomain = it }) { homeScopeSheet = false }
    val domainStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    var history by rememberSaveable { mutableStateOf(false) }
    var globalHistory by rememberSaveable { mutableStateOf(false) }
    fun openHistory(global: Boolean) {
        domainStates.removeState("full-history")
        globalHistory = global
        history = true
    }
    var aggregate by rememberSaveable { mutableStateOf(false) }
    var specialty by rememberSaveable { mutableStateOf("") }
    val lists = rootLabels.map { rememberLazyListState() }
    val libraryAnchors = remember { rootLabels.map { WorkAnchorState() } }
    // 站点详情会暂时替换发现页。保留每个分区的列表状态，使返回时仍能按条目键定位。
    val homeLists = prefs.homeDomains.associateWith { domain -> key(domain) { rememberLazyListState() } }
    LaunchedEffect(history) { if (!history) domainStates.removeState("full-history") }
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val importComic = rememberComicImport(store,prefs) { retry++ }
    var source by rememberSaveable { mutableStateOf<String?>(null) }
    var workId by rememberSaveable { mutableStateOf<String?>(null) }
    var chapterId by rememberSaveable { mutableStateOf<String?>(null) }
    var openingDownload by rememberSaveable { mutableStateOf(false) }
    var detail by rememberSaveable { mutableStateOf(false) }
    var backups by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf<String?>(null) }
    var siteOrder by rememberSaveable { mutableStateOf(false) }
    var plugins by rememberSaveable { mutableStateOf(false) }
    var shelfUpdates by rememberSaveable { mutableStateOf(false) }
    var authorPlaylists by rememberSaveable { mutableStateOf(false) }
    var libraryUpdates by rememberSaveable { mutableStateOf(false) }
    val unseenChapters by UnseenLibraryUpdates.count.collectAsState()
    LaunchedEffect(libraryUpdates, tab, shelfUpdates, unseenChapters) { if (libraryUpdates || tab == 1 && shelfUpdates) UnseenLibraryUpdates.seen() }
    var subscriptions by rememberSaveable { mutableStateOf(false) }
    var subscriptionEvents by rememberSaveable { mutableStateOf(false) }
    var subscriptionEventKey by rememberSaveable { mutableStateOf<String?>(null) }
    var subscriptionPost by rememberSaveable { mutableStateOf(false) }
    var subscriptionDetail by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var subscriptionNotificationEntry by rememberSaveable { mutableStateOf(false) }
    fun closeSubscriptions() {
        if (subscriptionEvents && !subscriptionNotificationEntry) subscriptionEvents = false
        else {
            subscriptions = false
            subscriptionEvents = false
            subscriptionNotificationEntry = false
            retry++
        }
    }
    var recordings by rememberSaveable { mutableStateOf(false) }
    var exportFiles by rememberSaveable { mutableStateOf(false) }
    var folderLibrary by rememberSaveable { mutableStateOf(false) }
    var concurrencySheet by rememberSaveable { mutableStateOf(false) }
    var categories by rememberSaveable { mutableStateOf(false) }
    var recordingId by rememberSaveable { mutableStateOf<String?>(null) }
    var recordingVolume by rememberSaveable { mutableIntStateOf(0) }
    var recordingsRevision by remember { mutableIntStateOf(0) }
    val activity=androidx.activity.compose.LocalActivity.current as? MainActivity
    var discover by rememberSaveable { mutableStateOf(false) }
    var onlinePreview by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var onlineSource by rememberSaveable { mutableStateOf<String?>(null) }
    var onlineId by rememberSaveable { mutableStateOf<String?>(null) }
    var onlineEpisode by rememberSaveable { mutableStateOf<String?>(null) }
    var incomingChanges by remember {mutableStateOf(emptyList<PluginChange>())}
    var manualUpdate by remember {mutableIntStateOf(0)}
    val appUpdateCheck = remember { AppUpdateCheck() }
    var tavern by rememberSaveable { mutableStateOf(false) }
    var session by rememberSaveable { mutableStateOf<String?>(null) }
    val favoritesFilters = rememberLibraryFilters()
    val downloadsFilters = rememberLibraryFilters()
    val filters = if (tab == 2) downloadsFilters else favoritesFilters
    var selectionMode by rememberSaveable(tab) { mutableStateOf(false) }
    var selectedWorks by remember(tab) { mutableStateOf<Set<Pair<String, String>>>(emptySet()) }
    var confirmingDownloads by remember(tab) { mutableStateOf<List<LibraryWork>>(emptyList()) }
    var individualDelete by remember(tab) { mutableStateOf(false) }
    var favoriteAction by remember(tab) { mutableStateOf("") }
    var migration by remember { mutableStateOf(emptyList<LibraryWork>()) }
    var bulkWorking by remember { mutableStateOf(false) }
    var bulkError by remember { mutableStateOf(false) }
    var lastBackAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(tab, homeDomain, discover, settings, chapterId, history) { lastBackAt = 0L }
    LaunchedEffect(activity?.libraryLink) {
        if(activity?.libraryLink==true) {
            tab=1;shelfUpdates=true
            activity.consumeLibraryLink()
        }
    }
    LaunchedEffect(activity?.subscriptionLink){
        if(activity?.subscriptionLink==true){
            discover=false;tavern=false;session=null;plugins=false;backups=false;libraryUpdates=false;subscriptions=true
            subscriptionEvents=true;subscriptionNotificationEntry=true
            activity.consumeSubscriptionLink()
        }
    }
    val downloadListVisible = tab == 2 && !detail && chapterId == null && settings == null &&
        !discover && !recordings && !exportFiles && !folderLibrary && !categories && !backups &&
        !subscriptions && !plugins && !siteOrder && !libraryUpdates && !authorPlaylists && !tavern && session == null
    val monitorQueueFilter = downloadListVisible && (downloadsFilters.status == "0" || downloadsFilters.status == "1")
    val undoRevision = workUndoRevision()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val downloadRevision = DownloadChanges.revision
    // 首页先展示书库，再在后台准备收藏统计。下载页频繁变动时不反复聚合所有章节。
    val favoriteData by produceState<Result<org.json.JSONObject>?>(null, store, retry, undoRevision, downloadRevision) {
        if (tab != 1) {
            value = null
            snapshotFlow { tab == 1 || (tab == 0 && works != null) }.first { it }
            if (tab == 0) withFrameNanos { }
        }
        value = try {
            Result.success(withContext(Dispatchers.IO) { org.json.JSONObject(store.favoriteCardStats()) })
        } catch (error: StorageException) { Result.failure(error) }
    }
    LaunchedEffect(store, retry, undoRevision, downloadRevision, monitorQueueFilter, lifecycle) {
        failure = false
        try {
            // LibraryWork 含完整章节列表。深比较随查询放在后台，未变化时沿用已有快照。
            suspend fun load(previous: List<LibraryWork>?) = withContext(Dispatchers.IO) {
                val next = store.libraryWorks()
                if (previous != null && next == previous) previous else next
            }
            var current = load(works)
            works = current
            if (monitorQueueFilter) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (current.any { it.downloadStatus == 0 || it.downloadStatus == 1 }) {
                    kotlinx.coroutines.delay(1500)
                    current = load(current)
                    works = current
                }
            }
        } catch (error: StorageException) {
            failure = true
        }
    }
    val catalog = works
    val gameQueue by rememberGameQueue(store,retry,downloadListVisible)
    val gameTasks = gameQueue?.getOrNull().orEmpty()
    val queueOnline = DownloadQueue(prefs, catalog, gameTasks)
    val selected = remember(catalog, source, workId) {
        if (source == null || workId == null) null else catalog?.find { it.source == source && it.workId == workId }
    }
    val chapter = remember(selected, chapterId) {
        if (chapterId == null) null else selected?.chapters?.find { it.id == chapterId }
    }
    fun back() {
        openingDownload = false
        if (chapterId != null) {
            chapterId = null
            if (!detail) { source = null; workId = null }
            retry++
        } else { detail = false; source = null; workId = null }
    }
    BackHandler(true) {
        when {
            siteOrder -> siteOrder = false
            settings != null -> settings = null
            openingDownload || detail || chapterId != null -> back()
            history -> history = false
            selectionMode -> { selectionMode = false; selectedWorks = emptySet() }
            tab != 0 -> tab = 0
            homeDomain.isNotEmpty() -> homeDomain = ""
            else -> {
                val now = SystemClock.elapsedRealtime()
                if (lastBackAt != 0L && now - lastBackAt < 2_000L) activity?.finish() else {
                    lastBackAt = now
                    activity?.let { android.widget.Toast.makeText(it, prefs.tr("再按一次返回键退出"), android.widget.Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }
    ClientUpdates(prefs,manualUpdate,appUpdateCheck,homeVisible=!discover && !plugins && !libraryUpdates && !authorPlaylists && !subscriptions && !backups && settings == null && !tavern && session==null && !detail && chapterId==null,
        pluginsVisible=plugins,aboutVisible=settings=="关于",onReview={incomingChanges=it;plugins=true})
    if (authorPlaylists) {
        SavedAuthorPlaylists(store, prefs) { authorPlaylists = false }
        return
    }
    if (migration.isNotEmpty()) {
        FavoriteMigration(store,prefs,migration) { migration=emptyList();selectionMode=false;selectedWorks=emptySet();retry++ }
        return
    }
    if (plugins) { PluginManager(prefs,incomingChanges,{manualUpdate++},addAtStart=siteOrder && incomingChanges.isEmpty()) { incomingChanges=emptyList();plugins=false;sourceRevision++ }; return }
    if (siteOrder) { SiteOrderPage(prefs, { plugins=true }, { found -> incomingChanges=found; plugins=true }) { siteOrder = false; sourceRevision++ }; return }
    if (discover) {
        domainStates.SaveableStateProvider("discovery-route") {
        val notificationRead = if (subscriptions) subscriptionEventKey?.let { key ->
            SubscriptionRead(key, onlineSource.orEmpty(), onlineId.orEmpty(), onlineEpisode, subscriptionPost, subscriptionDetail)
        } else null
        CompositionLocalProvider(LocalSubscriptionRead provides notificationRead) {
        Discovery(store,prefs,onlineSource,onlineId,onlineEpisode,aggregate,homeDomain,onlinePreview,specialty, manageSites={siteOrder=true},enterDomain = { chosen ->
            domainStates.removeState("discovery-route")
            homeDomain = chosen; tab = 0; history = false; discover = false; aggregate = false
            specialty = ""
            subscriptionEventKey = null
            subscriptionDetail = null
            onlineSource = null; onlineId = null; onlineEpisode = null
        }) {
            domainStates.removeState("discovery-route")
            discover=false;onlineSource=null;onlineId=null;onlineEpisode=null;onlinePreview=null;aggregate=false;specialty="";subscriptionEventKey=null;subscriptionDetail=null;retry++
        }
        }
        }
        return
    }
    if (tavern || session != null) {
        TavernLibrary(store, prefs, session) { tavern=false; session=null; retry++ }
        return
    }
    if(libraryUpdates){
        LibraryUpdates(store,prefs,{retry++},{s,id->onlineSource=s;onlineId=id;discover=true}){libraryUpdates=false;retry++}
        return
    }
    if(subscriptions){
        SubscriptionUpdates(store,prefs,subscriptionEvents,{subscriptionEvents=true},
            {event ->
                onlineSource=event.source;onlineId=event.work;onlineEpisode=event.chapter
                subscriptionEventKey=event.key;subscriptionPost=event.post;subscriptionDetail=event.detail;discover=true
            },::closeSubscriptions)
        return
    }
    if(recordings){RecordingLibrary(store,prefs,recordingId,recordingVolume){
        recordings=false; recordingId=null; recordingsRevision++
    };return}
    if (exportFiles) { ExportLibrary(prefs) { exportFiles=false }; return }
    if (folderLibrary) { FolderLibrary(prefs) { folderLibrary = false }; return }
    if (backups) { Backups(store,prefs,restored) { backups=false; retry++ }; return }
    if (categories) { CategoryManager(store, prefs) { categories = false; retry++ }; return }
    settings?.let { section ->
        if (section == "存储") {
            StoragePage(store, prefs, {
                shelves.previews.clear()
                shelves.revision++
                retry++
            }) { settings = null; retry++ }
            return
        }
        SettingsPage(prefs, section, appUpdateCheck, { settings = null }, { backups = true },
            { libraryUpdates = true }, { subscriptions = true }, { categories = true })
        return
    }
    if (failure) { Failure("加载失败", prefs::tr) { retry++ }; return }
    if (catalog == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val libraryPage: @Composable () -> Unit = {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            if (selected != null && detail) {
                Row(Modifier.fillMaxWidth().padding(end=16.dp), verticalAlignment=Alignment.CenterVertically) {
                    ParkBackButton(prefs, onClick=::back)
                    Text(selected.title, Modifier.weight(1f).padding(vertical=8.dp),
                        style=MaterialTheme.typography.titleLarge, fontFamily=FontFamily.Serif)
                }
                if (tab == 1 && selected.source != "local") TextButton(onClick = {
                    onlineSource=selected.source;onlineId=selected.workId;discover=true
                }) { Text(prefs.tr("作品详情")) }
                if (selected.media == "comic" && selected.chapters.isNotEmpty()) ComicExports(selected, prefs)
                if (selected.downloaded && tab == 2) {
                    DownloadActions(store, selected, prefs) { whole ->
                        if (whole) back()
                        retry++
                    }
                }
                if (selected.invalidDownload || selected.chapters.isEmpty()) {
                    Text(prefs.tr(if (selected.invalidDownload) "下载记录恢复失败" else "未完成"), Modifier.padding(16.dp))
                }
                LazyColumn {
                    items(selected.chapters) { row ->
                        ListItem(headlineContent = { Text(row.title) }, modifier = Modifier.clickable { chapterId = row.id })
                    }
                }
                return@Column
            }
            fun open(row: LibraryWork) {
                if (row.source == "tavern-session") {
                    session = row.workId
                } else if (!row.downloaded && (tab == 1 || row.media != "video" || row.contentDomain in setOf("shortvideo","aiDrama","asmr"))) {
                    onlineEpisode = row.historyChapter.takeIf { tab == 0 && (row.media in setOf("comic", "novel") || row.contentDomain in setOf("aiDrama","asmr")) }
                    onlineSource = row.source; onlineId = row.workId; discover = true
                } else {
                    source = row.source; workId = row.workId
                    val resume = row.chapters.find { it.id == row.historyChapter } ?: row.chapters.firstOrNull().takeIf { row.historyChapter == null }
                    detail = tab != 0 || resume == null
                    chapterId = if (detail) null else resume?.id
                }
            }
            fun openDownload(row: LibraryWork, direct: Boolean) {
                source=row.source
                workId=row.workId
                chapterId=null
                detail=!direct
                openingDownload=direct
            }
            val tabRows = remember(catalog, tab) {
                catalog.filter { row ->
                    when(tab) { 0 -> row.historyMs != null; 1 -> row.favorite; 2 -> row.downloaded; else -> false }
                }
            }
            val restrictHistory = tab == 0 && prefs.hasBlockRules && !shelves.showBlocked
            // key 会求 hashCode，避免每次重组都遍历全部书目及章节。
            val rowsKey = remember(tabRows) { Any() }
            val visibleHistory = key(rowsKey, restrictHistory, prefs.filterJson) {
                produceState<Result<List<LibraryWork>>?>(if (restrictHistory) null else Result.success(tabRows), retry) {
                    if (restrictHistory) value = try {
                        Result.success(withContext(Dispatchers.IO) {
                            prefs.contentFilter().use { filter ->
                                tabRows.filter { row ->
                                    val raw = store.storedWork(row.source, row.workId)
                                    val item = raw?.let { org.json.JSONObject(it) } ?: org.json.JSONObject()
                                    filter.workMatch(row.source,row.workId,row.title,item.filterTags(),item.filterAuthors()) == null
                                }
                            }
                        })
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { Result.failure(e) }
                }
            }
            val siteByKey = remember(shelves.catalog) { shelves.catalog.orEmpty().associateBy { it.getString("key") } }
            val missingKinds = remember(tab, tabRows, siteByKey, filters.media.isNotEmpty()) {
                if (tab != 2 || filters.media.isEmpty()) emptySet() else tabRows.asSequence()
                    .filter { !it.invalidDownload && it.itemKind == null && it.source !in siteByKey }
                    .map { it.source }.toSet()
            }
            val sourceKinds by key(missingKinds, shelves.revision, retry) {
                produceState<Result<Map<String, String>>?>(if (missingKinds.isEmpty()) Result.success(emptyMap()) else null) {
                    if (missingKinds.isNotEmpty()) value = try {
                        Result.success(sourceCall(context, prefs.proxy) { service, request ->
                            service.librarySourceKinds(missingKinds.toList(), request)
                        })
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { Result.failure(e) }
                }
            }
            val damagedRows = remember(tab, tabRows, siteByKey, filters.status, filters.source, filters.domain) {
                if (tab == 2) tabRows.filter { row ->
                    row.invalidDownload && (filters.status.isEmpty() || filters.status == "4") &&
                        (filters.source.isEmpty() || filters.source == row.source) &&
                        (filters.domain.isEmpty() || filters.domain == siteByKey[row.source]?.optString("category"))
                } else emptyList()
            }
            val favoriteStats = if (tab == 1) favoriteData?.getOrNull() else null
            val entries by remember(tab, tabRows, filters, visibleHistory, favoriteStats, siteByKey, missingKinds, sourceKinds) { derivedStateOf {
                if (tab == 0) return@derivedStateOf visibleHistory.value?.getOrNull().orEmpty()
                val rows = tabRows.filter {
                    (tab != 2 || !it.invalidDownload) &&
                        (it.itemKind != null || it.source !in missingKinds || sourceKinds?.isSuccess == true) &&
                        filters.matches(it, siteByKey[it.source]?.optString("type") ?: sourceKinds?.getOrNull()?.get(it.source))
                }
                if (tab == 1) return@derivedStateOf favoriteStats?.let { prefs.favoriteRows(rows, it) }.orEmpty()
                when (filters.sort) {
                    "title" -> rows.sortedBy { it.title.lowercase() }
                    "source" -> rows.sortedWith(compareBy<LibraryWork> { it.source }.thenBy { it.title.lowercase() })
                    else -> rows
                }
            } }
            fun keyOf(row: LibraryWork) = row.source to row.workId
            fun toggleSelection(row: LibraryWork) {
                val key = keyOf(row)
                selectedWorks = if (key in selectedWorks) selectedWorks - key else selectedWorks + key
                if (tab == 1 && selectedWorks.isEmpty()) selectionMode = false
            }
            fun clearSelection() {
                selectedWorks = emptySet()
                selectionMode = false
            }
            val selectedRows = if (selectedWorks.isEmpty()) emptyList() else {
                val candidates = if (tab == 2) tabRows else entries
                remember(candidates, selectedWorks) { candidates.filter { keyOf(it) in selectedWorks } }
            }
            var refreshing by remember(tab) { mutableStateOf(false) }
            fun refresh(allFavorites: Boolean = false) {
                if(refreshing)return
                if(tab==0) {
                    if (prefs.dataSaver) return
                    shelves.previews.clear();shelves.catalog=null;shelves.revision++;retry++
                    return
                }
                refreshing=true
                scope.launch {
                    val message=try {
                        val selectedCategory=when {
                            allFavorites -> null
                            filters.uncategorized -> 0L
                            filters.category.isEmpty() -> null
                            else -> withContext(Dispatchers.IO) { store.libraryCategories(null,null).first { it.name==filters.category }.id }
                        }
                        val raw=sourceCall(context,prefs.proxy){s,r->s.checkFavorites(store,selectedCategory,downloadDirectory(context,prefs.downloadDirectory),true,r)}
                        prefs.updateOutcome(org.json.JSONObject(raw))
                    }catch(e:kotlinx.coroutines.CancellationException){throw e}
                    catch(_:Exception){prefs.tr("站点加载失败，请重试")}
                    finally {refreshing=false;retry++}
                    android.widget.Toast.makeText(context,message,android.widget.Toast.LENGTH_LONG).show()
                }
            }
            val isGrid = if (tab == 2) prefs.downloadsGrid else prefs.favoritesGrid
            val recordingsData by rememberRecordings(store, tab == 2, recordingsRevision)
            val recordingRows by remember(tab, filters, recordingsData, catalog) { derivedStateOf {
                if (tab == 2 && !selectionMode)
                    recordingsData?.getOrNull().orEmpty().filter { filters.matchesRecording(it, catalog) } else emptyList()
            } }
            val visibleGames by remember(tab, filters, gameTasks, catalog) { derivedStateOf {
                if (tab == 2 && !selectionMode) gameTasks.filter { filters.matchesGame(it,catalog) } else emptyList()
            } }
            val enabledSiteCount by produceState<Int?>(null, tab, sourceRevision) {
                if (tab != 3) return@produceState
                value = try {
                    org.json.JSONObject(sourceCall(context,prefs.proxy) { service,request -> service.pluginRegistry(request) })
                        .getJSONArray("sources").objects().count { it.optBoolean("enabled",true) }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { null }
            }
            val configuration=LocalConfiguration.current
            val phoneLibrary=configuration.smallestScreenWidthDp < 600 && tab in 1..2
            val columns = adaptiveGridColumns(configuration.screenWidthDp, configuration.fontScale,
                prefs.gridColumns, landscape = false)
            if(tab==1 && filters.advanced) FavoriteOptions(prefs,tabRows){filters.advanced=false}
            if(tab==2 && filters.advanced) DownloadFilters(filters,prefs)
            if(tab==2 && concurrencySheet) DownloadLimitSheet(prefs) { concurrencySheet=false }
            suspend fun runBulk(rows: List<LibraryWork> = selectedRows, keepSelection: Boolean = false, action: (LibraryWork) -> Unit) {
                if (bulkWorking) return
                bulkWorking = true
                bulkError = false
                try {
                    for (row in rows) {
                        withContext(Dispatchers.IO) { action(row) }
                        if (!keepSelection) selectedWorks = selectedWorks - keyOf(row)
                    }
                    if (!keepSelection) clearSelection()
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { bulkError = true }
                finally { bulkWorking = false; retry++ }
            }
            if (confirmingDownloads.isNotEmpty()) {
                val targets = confirmingDownloads
                AlertDialog(
                    onDismissRequest = { confirmingDownloads = emptyList() },
                    title = { Text(prefs.tr("删除下载？")) },
                    text = { Text(prefs.tr(if (individualDelete && targets.singleOrNull()?.source == "local") "导入的本地文件会被删除。" else "已下载的文件也会一并删除。")) },
                    dismissButton = { TextButton(onClick = { confirmingDownloads = emptyList() }) { Text(prefs.tr("取消")) } },
                    confirmButton = { TextButton(onClick = {
                        confirmingDownloads = emptyList()
                        scope.launch { runBulk(targets) { row -> store.deleteDownload(row.source, row.workId, emptyList()) } }
                    }) { Text(prefs.tr("删除")) } },
                )
            }
            if (favoriteAction == "remove") {
                AlertDialog(onDismissRequest = { favoriteAction = "" },
                    title = { Text(prefs.tr("取消收藏 {value0} 部作品？", mapOf("value0" to selectedRows.size.toString()))) },
                    dismissButton = { TextButton(onClick = { favoriteAction = "" }) { Text(prefs.tr("取消")) } },
                    confirmButton = { TextButton(onClick = {
                        favoriteAction = ""
                        scope.launch { runBulk { row -> store.saveWorkSummary(row.source, row.favoriteSummary(), false) } }
                    }) { Text(prefs.tr("取消收藏")) } })
            }
            if (favoriteAction == "categories") {
                val single = selectedRows.singleOrNull()
                FavoriteCategories(store, prefs, single?.source, single?.workId, { favoriteAction = "" }) { ids ->
                    favoriteAction = ""
                    scope.launch { runBulk { row -> store.favoriteWithCategories(row.source, row.favoriteSummary(), ids) } }
                }
            }
            fun openDetails(row: LibraryWork) {
                if (row.source == "local" || row.downloaded && shelves.catalog?.none { it.optString("key") == row.source } == true) {
                    source = row.source; workId = row.workId; detail = true
                } else if (row.source == "tavern-session") session = row.workId
                else { onlineSource = row.source; onlineId = row.workId; onlineEpisode = null; discover = true }
            }
            val limitedOverview = if (homeDomain.isEmpty() && (prefs.homeMedia != "all" || prefs.homeDimension != "all")) prefs.homeDomains.toSet() else null
            if (history) {
                domainStates.SaveableStateProvider("full-history") {
                    val initialDomain = if (globalHistory) "" else homeDomain
                    TranslationPage(initialDomain) {
                        HistoryPage(store, prefs, tabRows, shelves.catalog.orEmpty(), initialDomain, retry,
                            if (globalHistory) null else limitedOverview,
                            resume = ::open, details = ::openDetails, changed = { retry++ }, back = { history = false })
                    }
                }
                return@Column
            }
            fun openShelf(site: String, item: org.json.JSONObject?) {
                onlineSource=site; onlineId=item?.getString("id"); onlinePreview=item; discover=true
            }
            RootNavigation(tab, prefs, { lastBackAt = 0L; tab = it }, badges = listOf(0, unseenChapters, 0, 0)) {
                LoadHomeSites(shelves,prefs,tab != 3 && chapterId == null)
                if (tab == 1 && shelfUpdates) {
                    LibraryUpdates(store, prefs, { retry++ },
                        { s, id ->
                            val row=catalog.firstOrNull { it.source==s && it.workId==id }
                            if(row!=null) openDetails(row) else { onlineSource=s; onlineId=id; discover=true }
                        }, shelfChapter={ s, id, episode ->
                            val local=catalog.firstOrNull { it.source==s && it.workId==id && it.downloaded && it.chapters.any { ch -> ch.id==episode } }
                            if (local!=null) { source=s; workId=id; detail=false; chapterId=episode }
                            else { onlineSource=s; onlineId=id; onlineEpisode=episode; discover=true }
                        },
                        subscriptions={ subscriptionEvents=true; subscriptions=true }) { shelfUpdates=false }
                    return@RootNavigation
                }
                if (tab == 1 && favoriteStats == null) {
                    if (favoriteData?.isFailure == true) Failure("加载失败", prefs::tr) { retry++ }
                    else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    return@RootNavigation
                }
                val openRankings = { specialty = "排行榜"; discover = true }
                val openReverseSearch = { specialty = "图片反搜"; discover = true }
                val openAllSites = { specialty = ""; aggregate = false; onlineSource = null; onlineId = null; discover = true }
                val openSearch = { aggregate = true; discover = true }
                val toggleBlocked = {
                    val next = !shelves.showBlocked
                    shelves.showBlocked = next
                    android.widget.Toast.makeText(
                        context,
                        prefs.tr(if (next) "已显示屏蔽内容" else "已隐藏屏蔽内容"),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
                @Composable
                fun DiscoveryToolbar() {
                    HomeBar(
                        prefs = prefs,
                        onHome = { homeDomain = "" },
                        onRankings = openRankings,
                        onReverseSearch = openReverseSearch,
                        onSearch = openSearch,
                        onOpenScope = { homeScopeSheet = true },
                        onSubscriptions = { subscriptions = true },
                        onAllSites = openAllSites.takeIf { homeDomain.isNotEmpty() },
                        onHistory = { openHistory(global = true) },
                        onTranslate = { confirmHomeTranslation = true },
                        showBlocked = shelves.showBlocked,
                        onToggleBlocked = toggleBlocked,
                        onTavern = { tavern = true },
                    )
                }
                @Composable
                fun DiscoveryCategories() {
                    DomainLinks(
                        prefs = prefs,
                        current = homeDomain,
                        openScope = { homeScopeSheet = true },
                        openAllSites = openAllSites,
                    ) { homeDomain = it }
                }
                val recentPositions by produceState<Result<WorkCardProgress>?>(null,tab,retry,undoRevision,prefs.dataSaver,tabRows,isGrid,phoneLibrary) {
                    if (tab == 0 && !prefs.dataSaver || tab == 1 && phoneLibrary && isGrid) value = try { Result.success(withContext(Dispatchers.IO) {
                        loadWorkCardProgress(store)
                    }) } catch (e:kotlinx.coroutines.CancellationException){throw e} catch(e:Exception){Result.failure(e)}
                }
                val shelfProgress = remember(tab, catalog, recentPositions, prefs.incognito) {
                    val data = if (prefs.incognito) null else recentPositions?.getOrNull()
                    if (tab != 0) WorkCardProgress.Empty else (data ?: WorkCardProgress.Empty).withFavorites(
                        catalog.asSequence().filter { it.favorite }.map { it.source to it.workId }.toSet())
                }
                fun LazyListScope.recentHistory() {
                    if (prefs.dataSaver) {
                        item {
                            Column(Modifier.padding(horizontal=16.dp, vertical=8.dp)) {
                                Text(prefs.tr("省流量模式"), style=MaterialTheme.typography.labelLarge)
                                Text(prefs.tr(if (prefs.dataSavingMode=="super") "主页和域页仅显示站点入口；站点页不自动加载作品，只响应搜索"
                                    else "主页和域页仅显示站点入口，进入站点后再加载作品"),style=MaterialTheme.typography.bodySmall)
                            }
                        }
                        return
                    }
                    if (visibleHistory.value?.isFailure==true || recentPositions?.isFailure==true) {
                        item { Failure("加载失败",prefs::tr) { retry++ } };return
                    }
                    val positions=recentPositions?.getOrNull()?.positions.orEmpty()
                    val rows=entries.asSequence().filter { row ->
                        val domain=row.contentDomain ?: siteByKey[row.source]?.optString("category")
                        (row.source to row.workId) in positions && (homeDomain.isEmpty() || domain==homeDomain) &&
                            (limitedOverview==null || domain in limitedOverview)
                    }.take(20).toList()
                    if (rows.isEmpty()) return
                    item {
                        ParkSectionHeader(
                            title = prefs.tr("继续看"),
                            titleStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        ) {
                            TextButton(
                                onClick = { openHistory(global = false) },
                                modifier = Modifier.widthIn(min = 48.dp).heightIn(min = 48.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) {
                                Text(prefs.tr("全部"), style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    item { RecentHistoryCards(store,prefs,rows,positions,siteByKey,shelves.translation.enabled(prefs),
                        changed={retry++},openExisting={site,id->
                            val match=catalog.firstOrNull { it.source==site && it.workId==id }
                            if(match!=null) openDetails(match)
                            else { onlineSource=site;onlineId=id;onlineEpisode=null;discover=true }
                        }) { row, resume ->
                        if (resume) open(row) else openDetails(row)
                    } }
                }
                val phoneHome = tab==0 && configuration.smallestScreenWidthDp < 600
                if (tab == 0 && homeDomain.isNotEmpty() && homeDomain in prefs.homeDomains) {
                    domainStates.SaveableStateProvider(homeDomain) {
                        Column(Modifier.fillMaxSize()) {
                            if (phoneHome) {
                                DiscoveryToolbar()
                                DiscoveryCategories()
                                ActiveScopeBar(
                                    prefs = prefs,
                                    current = homeDomain,
                                    openSheet = { homeScopeSheet = true },
                                ) { homeDomain = it }
                            }
                            PullToRefreshBox(isRefreshing=refreshing,onRefresh={ refresh() }) {
                                LazyColumn(
                                    state = homeLists.getValue(homeDomain),
                                    contentPadding = PaddingValues(bottom = 16.dp),
                                ) {
                                    if (!phoneHome) {
                                        item {
                                            DiscoveryToolbar()
                                        }
                                        item {
                                            DiscoveryCategories()
                                        }
                                        item {
                                            ActiveScopeBar(
                                                prefs = prefs,
                                                current = homeDomain,
                                                openSheet = { homeScopeSheet = true },
                                            ) { homeDomain = it }
                                        }
                                    }
                                    recentHistory()
                                    homeShelves(shelves,store,prefs,homeDomain,chapterId==null,shelfProgress,{ retry++ },{homeDomain=it},::openShelf) { discover=true }
                                }
                            }
                        }
                    }
                    return@RootNavigation
                }
                val palette=MaterialTheme.colorScheme
                val cardColor=if(palette.surface.luminance()<palette.onSurface.luminance()) palette.surfaceContainer else palette.surfaceContainerLowest
                val libraryGrid = tab in 1..2 && isGrid && (tab != 1 || remember(entries, siteByKey) {
                    entries.none { row ->
                        row.media == "novel" || row.contentDomain == "novel" || siteByKey[row.source]?.optString("type") == "novel"
                    }
                })
                val libraryColumns = if (libraryGrid) columns else 1
                val queueActions = tab == 2 && (tabRows.isNotEmpty() || gameTasks.isNotEmpty())
                // 筛选与状态提示共用一行，录制、异常下载和游戏任务单列，不计入普通作品序号。
                val libraryHeaders = 1 + (if (queueActions) 1 else 0) + damagedRows.size + recordingRows.size + visibleGames.size
                if (tab in 1..2) PreserveWorkAnchor(lists[tab], libraryColumns, entries.size, libraryHeaders, libraryAnchors[tab])
                val pageContent: @Composable ()->Unit = { LazyColumn(state = lists[tab], modifier = Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, contentPadding = PaddingValues(top=if(configuration.smallestScreenWidthDp >= 600) 8.dp else 0.dp,bottom=12.dp)) {
                    if (!phoneHome && tab !in 1..2) item {
                        if (tab == 0) {
                            DiscoveryToolbar()
                        }
                        else Row(Modifier.fillMaxWidth().heightIn(min=48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            ParkBarTitle(prefs.tr(rootLabels[tab]))
                            if (tab == 3) {
                                Text(
                                    text = "HentaiPark",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontFamily = FontFamily.Serif,
                                )
                            }
                        }
                    }
                    when (tab) {
                        0 -> {
                            if (!phoneHome) {
                                item {
                                    DiscoveryCategories()
                                }
                                item {
                                    ActiveScopeBar(
                                        prefs = prefs,
                                        current = "",
                                        openSheet = { homeScopeSheet = true },
                                    ) { homeDomain = it }
                                }
                            }
                            recentHistory()
                        }
                        2 -> if (queueActions) item {
                            FlowRow(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (resume in listOf(false, true)) {
                                    val allowed = if (resume) setOf(2, 4) else setOf(0, 1)
                                    val targets = tabRows.filter { it.downloadStatus in allowed }
                                    val gameTargets = gameTasks.filter { it.getString("status") in (if (resume) setOf("paused","failed") else setOf("queued","running")) }
                                    ParkTool(prefs.tr(if (resume) "全部继续" else "全部暂停"),
                                        if (resume) R.drawable.play_action else R.drawable.pause_action,
                                        enabled = (targets.isNotEmpty() || gameTargets.isNotEmpty()) && !bulkWorking) {
                                        scope.launch {
                                            try {
                                                for (row in gameTargets) {
                                                    val key = row.gameKey()
                                                    withContext(Dispatchers.IO) { store.changeGameDownload(key.parts(),if (resume) "resume" else "pause") }
                                                    if (!resume) GameQueueGrants.take(key)?.close()
                                                }
                                                runBulk(targets) { row -> store.setDownloadQueued(row.source, row.workId, resume) }
                                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                            catch (_:Exception) { bulkError=true }
                                            finally { DownloadChanges.notifyQueued() }
                                        }
                                    }
                                }
                            }
                        }
                        3 -> {
                            item {
                                var failed by remember { mutableStateOf(false) }
                                var saving by remember { mutableStateOf(false) }
                                Box(Modifier.widthIn(max=760.dp).padding(start=16.dp, end=16.dp, top=12.dp)) {
                                val toggle = Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).toggleable(prefs.incognito, enabled=!saving, role=Role.Switch) { enabled ->
                                        saving = true
                                        scope.launch {
                                            try { prefs.setPrivateMode(enabled); failed = false }
                                            catch (_: StorageException) { failed = true }
                                            finally { saving = false }
                                        }
                                    }
                                if (configuration.smallestScreenWidthDp < 600) {
                                    val extraScale=(LocalDensity.current.fontScale - 1f).coerceIn(0f,1f)
                                    val verticalInset = (8f + .6f * extraScale).dp
                                    val descriptionLine=(16f+.5f*extraScale).sp
                                    Row(toggle.background(cardColor).heightIn(min=64.dp).padding(start=16.dp,end=20.dp,top=verticalInset,bottom=verticalInset),
                                        verticalAlignment=Alignment.CenterVertically) {
                                        Icon(painterResource(R.drawable.visibility_off), null)
                                        Spacer(Modifier.width(16.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(prefs.tr("无痕模式"), fontSize=14.sp,lineHeight=16.sp,letterSpacing=0.sp)
                                            Text(prefs.tr("暂停记录历史、阅读进度与已读状态"),fontSize=14.sp,lineHeight=descriptionLine,letterSpacing=0.sp,
                                                color=palette.onSurfaceVariant)
                                        }
                                        Spacer(Modifier.width(16.dp))
                                        Switch(prefs.incognito, enabled=!saving, onCheckedChange=null)
                                    }
                                } else ListItem(modifier=toggle, colors = ListItemDefaults.colors(containerColor = cardColor),
                                    leadingContent = { Icon(painterResource(R.drawable.visibility_off),null) },
                                    headlineContent = { Text(prefs.tr("无痕模式")) },
                                    supportingContent = { Text(prefs.tr("暂停记录历史、阅读进度与已读状态")) },
                                    trailingContent = { Switch(prefs.incognito, enabled = !saving, onCheckedChange = null) })
                                }
                                if (failed) Text(prefs.tr("保存失败，请重试"), Modifier.padding(horizontal = 16.dp))
                            }
                            for ((group, sections) in settingsGroups) {
                                item { Text(prefs.tr(group), Modifier.widthIn(max=760.dp).fillMaxWidth().padding(start=20.dp,end=20.dp,top=24.dp,bottom=8.dp),
                                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                items(sections) { section ->
                                    val summary=if(section=="站点") enabledSiteCount?.let { prefs.tr("{count} 个站点已启用", mapOf("count" to it.toString())) }.orEmpty()
                                        else prefs.sectionSummary(section)
                                    val top=if(section==sections.first())16.dp else 0.dp
                                    val bottom=if(section==sections.last())16.dp else 0.dp
                                    val open = { when(section) { "备份" -> backups=true; "站点" -> siteOrder=true; else -> settings=section } }
                                    if (configuration.smallestScreenWidthDp < 600) {
                                        Box(Modifier.padding(horizontal=16.dp)) {
                                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(top,top,bottom,bottom))
                                                .background(cardColor).clickable(onClick=open).padding(horizontal=16.dp,vertical=12.dp),
                                                verticalAlignment=Alignment.CenterVertically) {
                                                Box(Modifier.size(36.dp).background(palette.secondaryContainer,MaterialTheme.shapes.small),
                                                    contentAlignment=Alignment.Center) {
                                                    Icon(painterResource(settingsIcon(section)),null,Modifier.size(21.dp),tint=palette.onSecondaryContainer)
                                                }
                                                Spacer(Modifier.width(16.dp))
                                                Column(Modifier.weight(1f)) {
                                                    Text(prefs.tr(section),style=MaterialTheme.typography.bodyLarge)
                                                    if (summary.isNotEmpty()) {
                                                        Spacer(Modifier.height(2.dp))
                                                        Text(summary,style=MaterialTheme.typography.bodyMedium, color=palette.onSurfaceVariant,
                                                            maxLines=1,overflow=TextOverflow.Ellipsis)
                                                    }
                                                }
                                                Spacer(Modifier.width(12.dp))
                                                Icon(painterResource(R.drawable.settings_next),null,Modifier.size(24.dp),tint=palette.onSurfaceVariant)
                                            }
                                        }
                                    } else ListItem(headlineContent = { Text(prefs.tr(section)) }, supportingContent=summary.takeIf(String::isNotEmpty)?.let {{Text(it,maxLines=1,overflow=TextOverflow.Ellipsis)}},
                                        leadingContent={
                                            Box(Modifier.size(36.dp).background(MaterialTheme.colorScheme.secondaryContainer,MaterialTheme.shapes.small),
                                                contentAlignment=Alignment.Center) {
                                                Icon(painterResource(settingsIcon(section)),null,Modifier.size(21.dp),tint=MaterialTheme.colorScheme.onSecondaryContainer)
                                            }
                                        }, trailingContent={Icon(painterResource(R.drawable.settings_next),null,Modifier.size(18.dp))},
                                        modifier = Modifier.widthIn(max=760.dp).padding(horizontal = 16.dp).clip(RoundedCornerShape(top,top,bottom,bottom)).clickable(onClick=open), colors = ListItemDefaults.colors(containerColor = cardColor))
                                    if(section!=sections.last()) HorizontalDivider(Modifier.widthIn(max=760.dp).padding(horizontal=24.dp),color=palette.outlineVariant,thickness=if(configuration.smallestScreenWidthDp < 600) 1.dp else androidx.compose.ui.unit.Dp.Hairline)
                                }
                            }
                        }
                    }
                    if (tab == 1 || tab == 2) {
                        item(key = "filters/$tab") {
                            LibraryScopeChoices(tabRows, filters, prefs,store,shelves.catalog.orEmpty(),retry,
                                if (tab == 2) recordingsData?.getOrNull().orEmpty() else emptyList(), if (tab == 2) gameTasks else emptyList())
                            HorizontalDivider(Modifier.padding(horizontal=16.dp), color=palette.outlineVariant)
                            Spacer(Modifier.height(8.dp))
                            if (bulkError) Text(prefs.tr("保存失败，请重试"), Modifier.padding(horizontal=16.dp), color=palette.error)
                            if (tab == 2 && recordingsData?.isFailure == true) {
                                Failure("无法读取录制文件", prefs::tr) { recordingsRevision++ }
                            }
                            if (tab == 2 && gameQueue?.isFailure == true) Failure("下载记录恢复失败", prefs::tr) { retry++ }
                            if (missingKinds.isNotEmpty() && sourceKinds == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (sourceKinds?.isFailure == true) Failure("站点加载失败，请重试", prefs::tr) { retry++ }
                        }
                    }
                    if (tab == 2) items(damagedRows, key = { "invalid/" + it.source + ":" + it.workId }) { row ->
                        InvalidDownloadActions(store, row, prefs) { retry++ }
                    }
                    if (tab in 1..2 && entries.isEmpty() && recordingRows.isEmpty() && visibleGames.isEmpty() && (tab != 2 || (gameQueue?.isSuccess == true && sourceKinds?.isSuccess == true && recordingsData?.isSuccess == true && damagedRows.isEmpty()))) item {
                        val filtered = tab != 0 && (filters.active || tab==1 && (prefs.favoriteKind!="all" ||
                            prefs.favoriteSources.isNotEmpty() || prefs.favoriteOptions["libraryFilterDownloaded"]==true || prefs.favoriteOptions["libraryFilterUnread"]==true))
                        LibraryEmptyState(prefs, if (tab==1) R.drawable.nav_favorites else R.drawable.nav_downloads,
                            if (filtered) "没有符合条件的作品" else if (tab==1) "还没有收藏" else "没有下载任务",
                            if (filtered) "调整搜索或筛选条件试试" else if (tab==1) "在作品详情页点“收藏”，作品就会出现在这里"
                            else "在作品详情页点击下载按钮，下载后可离线阅读或观看\n也可以导入本地的 CBZ / ZIP 漫画")
                    }
                    if (tab == 2) items(recordingRows, key={ "recording/" + it.getString("id") }) { row ->
                        RecordingEntry(store, prefs, row, { recordingsRevision++ }) { id, volume ->
                            recordingId=id; recordingVolume=volume; recordings=true
                        }
                    }
                    if (tab == 2) items(visibleGames,key={ "game/"+it.getJSONArray("key").toString() }) { row -> GameDownloadEntry(row,store,prefs) }
                    val displayed = entries
                    when {
                        libraryGrid -> items((displayed.size + columns - 1) / columns) { index ->
                            val start = index * columns
                            val group = displayed.subList(start, minOf(start + columns, displayed.size))
                            Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page).padding(top = 6.dp, bottom = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                for (row in group) {
                                    val favorite = tab == 1
                                    val stats = if (favorite) favoriteStats?.optJSONObject(row.source+":"+row.workId) else null
                                    val count = if (favorite) recentPositions?.getOrNull()?.positions?.get(keyOf(row))?.pageCount ?: 0L else 0L
                                    val progress = if (count > 0) ((row.historyPage+1).toFloat()/count).coerceIn(0f,1f) else 0f
                                    val readLabel = if (favorite) prefs.lastReadLabel(row.historyMs) else ""
                                    val progressLabel = if (progress > 0) prefs.tr("已读 {value0}%",mapOf("value0" to (progress*100).toInt().toString())) else ""
                                    Column(Modifier.weight(1f).combinedClickable(
                                        onClick = { if (selectionMode) toggleSelection(row) else open(row) },
                                        onLongClick = { selectionMode = true; toggleSelection(row) }
                                    ).semantics {
                                        if (favorite) stateDescription = listOf(readLabel,progressLabel).filter { it.isNotEmpty() }.joinToString(", ")
                                    }) {
                                        val coverClick = if (favorite || selectionMode) Modifier else Modifier.combinedClickable(
                                            onClick = { openDownload(row,true) },
                                            onLongClick = { selectionMode = true; toggleSelection(row) })
                                        Box(Modifier.fillMaxWidth().aspectRatio(PORTRAIT_COVER_ASPECT)
                                            .clip(RoundedCornerShape(ParkRadii.small)).then(coverClick)) {
                                            LibraryCover(store, row, prefs, Modifier.fillMaxSize(),
                                                description = if (favorite) null else prefs.tr("继续看"), subduedPlaceholder = true)
                                            if (favorite) Box(Modifier.padding(2.dp)) { FavoriteBadges(prefs,stats) }
                                            if (progress > 0) LinearProgressIndicator(progress = { progress },
                                                modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp),
                                                trackColor = ParkScrims.strong, gapSize = 0.dp,
                                                strokeCap = androidx.compose.ui.graphics.StrokeCap.Butt, drawStopIndicator = {})
                                            if (selectionMode) Surface(Modifier.align(Alignment.TopEnd).padding(5.dp),
                                                shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.surface) {
                                                Checkbox(keyOf(row) in selectedWorks, null, modifier = Modifier.size(24.dp))
                                            }
                                        }
                                        Spacer(Modifier.height(6.dp))
                                        RemoteText(row.title, filters.translation.enabled(prefs) && row.source!="local" && row.source!="tavern-session",
                                            prefs, MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), maxLines = 2)
                                        val metadata = buildList {
                                            if (!favorite || prefs.favoriteOptions["badgeSource"] == true)
                                                add(siteByKey[row.source]?.optString("name",row.source) ?: row.source)
                                            addAll(row.categoryNames)
                                            if (favorite && !phoneLibrary && readLabel.isNotBlank()) add(readLabel)
                                        }
                                        if (metadata.isNotEmpty()) Text(metadata.joinToString(" · "), Modifier.padding(top = 2.dp),
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                        tab != 0 -> libraryRows(store, prefs, entries, ::open, selectionMode, selectedWorks, ::toggleSelection,
                            filters.translation.enabled(prefs), if(tab==1)favoriteStats else null,
                            downloadOpen=if(tab==2) { row, direct -> if(direct || row.media=="bundle")openDownload(row,true) else openDetails(row) } else null,
                            queueOnline=queueOnline,
                            menu=if(tab==2) { row, info -> DownloadTaskMenu(store,row,info,prefs,
                                chapters={openDownload(row,true)},delete={individualDelete=true;confirmingDownloads=listOf(row)},
                                changed={retry++}) } else null, sites=siteByKey) { row ->
                            selectionMode=true;toggleSelection(row)
                        }
                    }
                    if (tab == 0) {
                        homeShelves(shelves,store,prefs,"",chapterId==null,shelfProgress,{ retry++ },{homeDomain=it},::openShelf) { discover=true }
                    }
                } }
                val content: @Composable () -> Unit = {
                    if (tab !in 1..2) pageContent() else Box(Modifier.fillMaxSize()) {
                        pageContent()
                        if (!selectionMode) WorkScrollToTop(lists[tab], prefs, libraryColumns, entries.size, libraryHeaders,
                            hideWhenIdle = tab == 2 && !libraryGrid)
                    }
                }
                if (tab == 1) {
                    Column(Modifier.fillMaxSize()) {
                        if (selectionMode) {
                            FavoriteSelectionHeader(prefs, selectedRows.size, !bulkWorking, ::clearSelection,
                                { favoriteAction = "categories" }, {
                                    scope.launch { runBulk { row -> store.markFavoriteRead(row.source, row.workId, row.media in setOf("video","voice")) } }
                                }, { migration = selectedRows.toList() }, { favoriteAction = "remove" })
                            content()
                        } else {
                            val actions = buildList<Pair<String, () -> Unit>> {
                                add("播放列表" to { authorPlaylists = true })
                                if (filters.uncategorized || filters.category.isNotEmpty()) add("检查当前分类的更新" to { refresh() })
                                add("检查全部更新" to { refresh(allFavorites = true) })
                                add("管理分类" to { categories = true })
                            }
                            LibraryHeader(rootLabels[tab], prefs, filters, isGrid, !bulkWorking, {
                                scope.launch {
                                    try {
                                        prefs.setLibraryGrid(false, !isGrid)
                                        libraryAnchors[1].update(lists[1], if (isGrid) 1 else columns, entries.size, libraryHeaders)
                                        bulkError = false
                                    }
                                    catch (_: StorageException) { bulkError = true }
                                }
                            }, actions, onUpdates={ shelfUpdates=true })
                            PullToRefreshBox(isRefreshing=refreshing,onRefresh={refresh()}) { content() }
                        }
                    }
                } else if (tab == 2) {
                    Column(Modifier.fillMaxSize()) {
                        if (!selectionMode) {
                            LibraryHeader(rootLabels[tab], prefs, filters, isGrid, !bulkWorking, {
                                scope.launch {
                                    try {
                                        prefs.setLibraryGrid(true, !isGrid)
                                        libraryAnchors[2].update(lists[2], if (isGrid) 1 else columns, entries.size, libraryHeaders)
                                        bulkError = false
                                    }
                                    catch (_: StorageException) { bulkError = true }
                                }
                            }, listOf("批量选择" to { selectionMode = true; selectedWorks = emptySet() },
                                "导入本地漫画" to importComic, "只读文件夹" to { folderLibrary = true },
                                "导出文件" to { exportFiles=true },
                                "下载并发设置" to { concurrencySheet=true }, "管理分类" to { categories=true },
                                "录制分卷" to { recordings=true }))
                        } else Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = ::clearSelection) {
                                Icon(painterResource(R.drawable.close_action), prefs.tr("取消选择"))
                            }
                            ParkBarTitle(prefs.tr("已选 {value0}", mapOf("value0" to selectedRows.size.toString())))
                            PageTranslationAction(prefs, filters.translation, true) { filters.translation = it }
                            fun changeQueue(resume: Boolean) {
                                val rows = selectedRows.filter { if (resume) it.downloadStatus in listOf(2,4) else it.downloadStatus in listOf(0,1) }
                                scope.launch { runBulk(rows, keepSelection = true) { store.setDownloadQueued(it.source, it.workId, resume) } }
                            }
                            IconButton(enabled = !bulkWorking, onClick = { changeQueue(false) }) {
                                Icon(painterResource(R.drawable.pause_action), prefs.tr("暂停"))
                            }
                            IconButton(enabled = !bulkWorking, onClick = { changeQueue(true) }) {
                                Icon(painterResource(R.drawable.play_action), prefs.tr("继续"))
                            }
                            IconButton(enabled = !bulkWorking && selectedRows.isNotEmpty(), onClick = { individualDelete=false; confirmingDownloads = selectedRows }) {
                                Icon(painterResource(R.drawable.delete_action), prefs.tr("删除"))
                            }
                        }
                        content()
                    }
                } else if (phoneHome) Column(Modifier.fillMaxSize()) {
                    DiscoveryToolbar()
                    DiscoveryCategories()
                    ActiveScopeBar(
                        prefs = prefs,
                        current = "",
                        openSheet = { homeScopeSheet = true },
                    ) { homeDomain = it }
                    PullToRefreshBox(isRefreshing=refreshing,onRefresh={ refresh() },modifier=Modifier.weight(1f)) { content() }
                } else if(tab==0) PullToRefreshBox(isRefreshing=refreshing,onRefresh={ refresh() },modifier=Modifier.fillMaxSize()) { content() }
                else content()
            }
        }
    }
    if (selected != null && chapter != null) {
        key(source, workId) {
            when (selected.media) {
                "novel" -> key(chapter.id) { NovelReader(store, selected, chapter, prefs, ::back) }
                "video" -> VideoReader(store, selected, chapter, prefs, { chapterId = it }, ::back)
                "bundle" -> key(chapter.id) { BundleReader(store, selected, chapter, prefs, ::back) }
                else -> ReaderBackPreview(::back, libraryPage) { ChapterReader(store, selected, chapter, prefs, ::back) { chapterId=it } }
            }
        }
        return
    }
    libraryPage()
    if (openingDownload && selected != null) {
        DownloadChapterPicker(store, selected, prefs, dismiss = ::back, changed = { back(); retry++ }) { id ->
            openingDownload = false
            if (selected.chapters.any { it.id == id }) chapterId = id
            else {
                onlineSource = selected.source; onlineId = selected.workId; onlineEpisode = id
                source = null; workId = null; discover = true
            }
        }
    }
}

private fun LibraryWork.favoriteSummary(): String = org.json.JSONObject()
    .put("id",workId).put("title",title).toString()

private fun LazyListScope.libraryRows(
    store: ProgressStore,
    prefs: ReaderPreferences,
    entries: List<LibraryWork>,
    open: (LibraryWork) -> Unit,
    selectionMode: Boolean = false,
    selected: Set<Pair<String, String>> = emptySet(),
    toggleSelection: (LibraryWork) -> Unit = {},
    translate: Boolean = false,
    favoriteStats: org.json.JSONObject? = null,
    downloadOpen: ((LibraryWork, Boolean)->Unit)? = null,
    queueOnline: Boolean = true,
    menu: (@Composable (LibraryWork, DownloadRowInfo?) -> Unit)? = null,
    sites: Map<String,org.json.JSONObject> = emptyMap(),
    longPress: ((LibraryWork)->Unit)? = null,
) {
    items(entries, key = { it.source + ":" + it.workId }) { row ->
        val info = if(downloadOpen!=null) rememberDownloadInfo(store,row,queueOnline) else null
        if (downloadOpen != null) {
            val checked = (row.source to row.workId) in selected
            val choose = { toggleSelection(row) }
            val press = longPress?.let { { it(row) } }
            val action = if (selectionMode) Modifier.toggleable(checked, role = Role.Checkbox) { choose() }
                else Modifier.combinedClickable(onLongClick = press, onClick = { downloadOpen(row,true) })
            Row(Modifier.widthIn(max = 960.dp).fillMaxWidth().then(action)
                .padding(start = ParkGap.page, end = 6.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (selectionMode) {
                    Checkbox(checked, onCheckedChange = null)
                    Spacer(Modifier.width(12.dp))
                }
                val thumb = if (selectionMode) Modifier else Modifier.combinedClickable(
                    onLongClick = press, onClick = { downloadOpen(row,false) })
                LibraryCover(store, row, prefs, Modifier.size(56.dp, 78.dp).then(thumb),
                    description = prefs.tr("详情"), subduedPlaceholder = true)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f).padding(end = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    RemoteText(row.title, translate && row.source!="local" && row.source!="tavern-session", prefs,
                        MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), maxLines = 2)
                    if (row.categoryNames.isNotEmpty()) Text(row.categoryNames.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    DownloadTaskStatus(row, info, queueOnline, prefs) { SiteMark(row.source,sites[row.source],prefs,16.dp) }
                }
                if (!selectionMode) {
                    DownloadTaskAction(store, row, info?.status ?: row.downloadStatus, prefs)
                    menu?.invoke(row,info)
                }
            }
            return@items
        }
        val novel = favoriteStats!=null && (row.media=="novel" || row.contentDomain=="novel" || sites[row.source]?.optString("type")=="novel")
        ListItem(leadingContent = if(novel && !selectionMode)null else {
            {
            if (selectionMode) Checkbox(checked = (row.source to row.workId) in selected, onCheckedChange = { toggleSelection(row) })
            else LibraryCover(store, row, prefs, Modifier.size(46.dp, 62.dp))
            }
        },
            headlineContent = { RemoteText(row.title, translate && row.source!="local" && row.source!="tavern-session", prefs,
                if(favoriteStats!=null) MaterialTheme.typography.bodyMedium else LocalTextStyle.current.copy(fontFamily = FontFamily.Serif)) },
            supportingContent = {
                Column {
                if(favoriteStats==null)
                    Text(row.categoryNames.ifEmpty { listOf(row.source) }.joinToString(" · "))
                if(favoriteStats!=null) Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    if(prefs.favoriteOptions["badgeSource"]==true) SiteMark(row.source,sites[row.source],prefs,16.dp)
                    Text(prefs.lastReadLabel(row.historyMs),style=MaterialTheme.typography.labelSmall)
                }
                }
            },
            trailingContent=when {
                menu!=null && !selectionMode -> {{menu(row,info)}}
                favoriteStats!=null -> {{FavoriteBadges(prefs,favoriteStats.optJSONObject(row.source+":"+row.workId))}}
                else -> null
            },
            modifier = Modifier.combinedClickable(onLongClick=longPress?.let { { it(row) } },
                onClick={if(selectionMode)toggleSelection(row) else open(row)}))
    }
}

@Composable
internal fun LibraryEmptyState(prefs: ReaderPreferences, icon: Int, title: String, hint: String,
                               action: (@Composable () -> Unit)? = null) {
    val extraActionSpace = if(action!=null && LocalConfiguration.current.smallestScreenWidthDp<600)
        (15f*(LocalDensity.current.fontScale-1f).coerceIn(0f,1f)).dp else 0.dp
    Box(Modifier.fillMaxWidth().padding(start=24.dp,end=24.dp,top=40.dp,bottom=32.dp+extraActionSpace), contentAlignment=Alignment.TopCenter) {
        Column(Modifier.widthIn(max=400.dp), horizontalAlignment=Alignment.CenterHorizontally) {
            Surface(shape=androidx.compose.foundation.shape.CircleShape, color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                Box(Modifier.size(72.dp),contentAlignment=Alignment.Center) {
                    Icon(painterResource(icon),null,Modifier.size(32.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(16.dp))
            val titleStyle=MaterialTheme.typography.titleLarge
            Text(prefs.tr(title),style=titleStyle,fontFamily=FontFamily.Serif,fontWeight=androidx.compose.ui.text.font.FontWeight.SemiBold,
                lineHeight=if(extraActionSpace>0.dp) titleStyle.lineHeight*.98f else titleStyle.lineHeight,
                letterSpacing=if(LocalConfiguration.current.smallestScreenWidthDp >= 600) 0.sp else if(LocalDensity.current.fontScale > 1f) .07.sp else .035.sp,
                textAlign=androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(prefs.tr(hint),style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign=androidx.compose.ui.text.style.TextAlign.Center)
            if (action != null) {
                Spacer(Modifier.height(24.dp))
                action()
            }
        }
    }
}
