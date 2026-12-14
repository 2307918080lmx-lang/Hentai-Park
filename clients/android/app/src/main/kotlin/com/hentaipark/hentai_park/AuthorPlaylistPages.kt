package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogWindowProvider
import android.view.Gravity
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.OfflineChapter
import uniffi.park_ffi.ProgressStore

@Composable
private fun PlaylistPosition(store: ProgressStore, prefs: ReaderPreferences, list: AuthorPlaylist) {
    val seconds by produceState(0L, list.source, list.current) {
        value = withContext(Dispatchers.IO) { store.detailResume(list.source, list.current)?.position ?: 0L }
    }
    Text(prefs.tr("第 {current} 条 / 共 {total} 条 · {time}", mapOf(
        "current" to (list.index + 1).toString(), "total" to list.items.size.toString(), "time" to playlistTime(seconds))))
}

private fun playlistTime(seconds: Long) = "${seconds / 3600}:${(seconds / 60 % 60).toString().padStart(2, '0')}:${(seconds % 60).toString().padStart(2, '0')}"

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AuthorVideos(store: ProgressStore, prefs: ReaderPreferences, source: String, url: String, author: String,
                          sites: List<JSONObject>, row: JSONObject?, back: () -> Unit, open: (JSONObject) -> Unit) {
    val context = LocalContext.current
    val reader = rememberSiteReader(prefs)
    val scope = rememberCoroutineScope()
    val screens = rememberSaveableStateHolder()
    val playlists = prefs.authorPlaylists
    var player by remember { mutableStateOf<AuthorPlaylist?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(attempt) {
        loaded = null
        loaded = try { playlists.load(); true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }
    var collection by remember { mutableStateOf<Job?>(null) }
    var collector by remember { mutableStateOf(AuthorPlaylistCollector()) }
    var count by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf<String?>(null) }
    var shouldPlay by remember { mutableStateOf(true) }
    var privacyGeneration by remember { mutableStateOf<Int?>(null) }
    var translation by rememberSaveable(source, url) { mutableStateOf(PageTranslation.Default) }
    fun collect(play: Boolean, retry: Boolean = false) {
        if (collection != null) return
        if (!retry) {
            collector = AuthorPlaylistCollector()
            count = 0
            shouldPlay = play
            privacyGeneration = prefs.privacyGeneration.takeUnless { prefs.incognito }
        }
        failure = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                while (!collector.complete) {
                    val options = JSONObject().put("page", collector.page).put("cursor", collector.cursor)
                        .put("options", JSONObject()).put("common", JSONObject())
                    val data = reader.read(context, prefs.proxy) { service, request ->
                        service.browse(source, BrowseMethod.SEARCH_LINK, JSONArray().put(url).put(options).toString(), request)
                    }
                    collector.append(JSONObject(data))
                    count = collector.items.size
                }
                val previous = playlists.lists[source to url]?.current
                val first = collector.items.keys.firstOrNull()
                val visible = first?.let {
                    AuthorPlaylist(source, url, author, collector.items.values.toList(),
                        previous?.takeIf(collector.items::containsKey) ?: first).visible(prefs)
                }
                if (visible == null) {
                    failure = "没有视频"
                } else {
                    playlists.save(visible) { !prefs.incognito && privacyGeneration == prefs.privacyGeneration }
                    if (shouldPlay) player = visible
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 原生请求取消也可能以 SourceFailure 返回。离开收集后不更新错误提示。
                ensureActive()
                failure = if (e is ManualReadDismissed) sourceMessage(e) else "加载失败"
            }
            finally { collection = null }
        }
        collection = job
        job.start()
    }

    player?.let { list ->
        AuthorPlaylistPlayer(store, prefs, list, privateCollection = privacyGeneration != prefs.privacyGeneration) {
            player = null
        }
        return
    }
    screens.SaveableStateProvider("author-videos") {
        TranslationPage(url) {
            if (row == null) {
                UseReaderToolbar()
                PlaylistHeader(prefs.tr("作者视频"), prefs, back) {
                    PageTranslationAction(prefs, translation, true) { translation = it }
                }
            }
            SiteBrowser(store, prefs, source, row?.getString("id"), row, catalog = sites, searchLink = url,
                linkTranslation = translation.enabled(prefs),
                linkHeader = {
                    val saved = playlists.lists[source to url]?.visible(prefs)
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text(author, style = MaterialTheme.typography.titleLarge,
                            fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold)
                        if (saved != null) PlaylistPosition(store, prefs, saved)
                        if (collection != null || failure != null)
                            Text(prefs.tr("已找到 {count} 条视频", mapOf("count" to count.toString())))
                        failure?.let { Text(prefs.tr(it)) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            when {
                                collection != null -> ParkTool(prefs.tr("取消"), R.drawable.close_action) { collection?.cancel() }
                                loaded == false -> ParkTool(prefs.tr("重试"), R.drawable.refresh_action) { attempt++ }
                                failure != null -> ParkTool(prefs.tr("重试"), R.drawable.refresh_action) { collect(shouldPlay, retry = true) }
                                saved == null -> Button(enabled = loaded == true, onClick = { collect(true) }) {
                                    Icon(painterResource(R.drawable.play_action), contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text(prefs.tr("播放全部"))
                                }
                            }
                            if (collection == null && saved != null) {
                                Button(onClick = {
                                    privacyGeneration = prefs.privacyGeneration.takeUnless { prefs.incognito }
                                    player = saved
                                }) {
                                    Icon(painterResource(R.drawable.play_action), contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text(prefs.tr("继续播放"))
                                }
                                if (failure == null) ParkTool(prefs.tr("更新列表"), R.drawable.refresh_action, enabled = !prefs.incognito) {
                                    collect(false)
                                }
                            }
                        }
                        if (collection != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (loaded == false) Text(prefs.tr("加载失败"))
                    }
                }, select = open)
        }
    }
}

@Composable
private fun PlaylistHeader(title: String, prefs: ReaderPreferences, close: () -> Unit, action: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.xs), verticalAlignment = Alignment.CenterVertically) {
        ParkBackButton(prefs, onClick = close)
        ParkBarTitle(title)
        action?.invoke()
    }
}

@Composable
internal fun SavedAuthorPlaylists(store: ProgressStore, prefs: ReaderPreferences, close: () -> Unit) {
    val playlists = prefs.authorPlaylists
    var attempt by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<AuthorPlaylist?>(null) }
    val loaded by produceState<Boolean?>(null, attempt) {
        value = null
        value = try { playlists.load(); true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }
    val listState = rememberLazyListState()
    selected?.let {
        AuthorPlaylistPlayer(store, prefs, it) { selected = null }
        return
    }
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        PlaylistHeader(prefs.tr("播放列表"), prefs, close)
        val visible = playlists.lists.values.mapNotNull { it.visible(prefs) }
        when {
            loaded == null -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            loaded == false -> Failure("加载失败", prefs::tr) { attempt++ }
            visible.isEmpty() -> Text(prefs.tr("没有播放列表"), Modifier.padding(16.dp))
            else -> LazyColumn(state = listState) {
                itemsIndexed(visible, key = { _, row -> JSONArray().put(row.source).put(row.url).toString() }) { _, row ->
                    ListItem(headlineContent = { Text(row.author) }, supportingContent = { PlaylistPosition(store, prefs, row) },
                        leadingContent = { Icon(painterResource(R.drawable.play_action), contentDescription = null) },
                        modifier = Modifier.clickable { selected = row })
                }
            }
        }
    }
}

private data class PlaylistMedia(val work: LibraryWork, val chapter: OfflineChapter, val detail: JSONObject)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AuthorPlaylistPlayer(store: ProgressStore, prefs: ReaderPreferences, playlist: AuthorPlaylist,
                                 privateCollection: Boolean = false, close: () -> Unit) {
    UseReaderToolbar()
    BackHandler(onBack = close)
    val context = LocalContext.current
    val reader = rememberSiteReader(prefs)
    val scope = rememberCoroutineScope()
    val privacy = remember { prefs.privacyGeneration.takeUnless { prefs.incognito || privateCollection } }
    fun canSave() = !prefs.incognito && prefs.privacyGeneration == privacy
    var current by remember { mutableStateOf(playlist.current) }
    val visible = playlist.copy(current = current).visible(prefs)
    if (visible == null) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            PlaylistHeader(playlist.author, prefs, close)
            Text(prefs.tr("没有视频"), Modifier.padding(16.dp))
        }
        return
    }
    val item = visible.items[visible.index]
    val id = visible.current
    var choosing by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    fun select(target: JSONObject) {
        val next = target.getString("id")
        if (next == id || switching) return
        switching = true
        saveFailed = false
        scope.launch {
            try {
                prefs.authorPlaylists.select(visible.copy(current = next), ::canSave)
                current = next
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { saveFailed = true }
            finally { switching = false }
        }
    }
    val previous = visible.items.getOrNull(visible.index - 1)
    val next = visible.items.getOrNull(visible.index + 1)
    val actions = VideoQueueActions(
        prefs.tr("列表 {current} / {total}", mapOf("current" to (visible.index + 1).toString(), "total" to visible.items.size.toString())),
        { choosing = true }, previous?.let { { select(it) } }, next?.let { { select(it) } }, ::canSave, saveFailed
    )

    var attempt by remember(id) { mutableIntStateOf(0) }
    val media by produceState<Result<PlaylistMedia>?>(null, playlist.source, id, attempt, prefs.filterJson) {
        value = null
        try {
            val args = JSONArray().put(id).put(item).toString()
            val detail = JSONObject(reader.read(context, prefs.proxy) { service, request ->
                service.browse(playlist.source, BrowseMethod.DETAIL, args, request)
            })
            val title = detail.getString("title")
            require(detail.optString("id", id) == id && title.isNotBlank())
            require(prefs.contentFilter().use { it.matchItem(playlist.source, detail) } == null)
            val manifest = JSONObject(sourceCall(context, prefs.proxy) { service, request -> service.sourceManifest(playlist.source, request) })
            val chapters = detail.optJSONArray("chapters").objects().mapNotNull { chapter ->
                chapter.optString("id").takeIf(String::isNotBlank)?.let { OfflineChapter(it, chapter.optString("title").ifBlank { title }) }
            }.ifEmpty { listOf(OfflineChapter(detail.optString("singleChapterId").ifBlank { "_" }, title)) }
            val result = withContext(Dispatchers.IO) {
                val summary = JSONObject(detail.toString()).put("id", id).put("mediaKind", "video")
                    .put("contentDomain", manifest.optString("category"))
                val favorite = if (canSave()) store.saveWorkSummary(playlist.source, summary.toString(), null)
                    else store.isFavorite(playlist.source, id)
                val last = store.detailResume(playlist.source, id)?.chapterId
                val work = LibraryWork(false, false, null, null, null, "video", playlist.source, id, title,
                    emptyList(), favorite, null, null, 0L, chapters, manifest.optString("category"), "video")
                PlaylistMedia(work, chapters.find { it.id == last } ?: chapters.first(), detail)
            }
            value = Result.success(result)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { value = Result.failure(e) }
    }
    val loaded = media?.getOrNull()?.takeIf { it.work.workId == id }
    if (loaded != null) {
        var chapter by remember(loaded) { mutableStateOf(loaded.chapter) }
        VideoReader(store, loaded.work, chapter, prefs, { selected -> chapter = loaded.work.chapters.first { it.id == selected } },
            close, loaded.detail.optString("description"), loaded.detail, actions)
    } else Column(Modifier.fillMaxSize().systemBarsPadding()) {
        PlaylistHeader(item.getString("title"), prefs, close)
        TextButton(onClick = actions.open) { Text(actions.label) }
        if (media?.isFailure == true) {
            Failure("加载失败", prefs::tr) { attempt++ }
            actions.next?.let { skip -> TextButton(onClick = skip) { Text(prefs.tr("跳过")) } }
        } else CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
        if (saveFailed) Text(prefs.tr("保存失败"))
    }
    if (choosing) {
        val dismiss = { choosing = false }
        val content: @Composable () -> Unit = {
            val colors = MaterialTheme.colorScheme
            Column(Modifier.fillMaxWidth().fillMaxHeight(.8f)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(prefs.tr("播放列表"), style = MaterialTheme.typography.bodyLarge)
                    Text(playlist.author, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                }
                LazyColumn(state = rememberLazyListState(visible.index)) {
                    itemsIndexed(visible.items, key = { _, entry -> entry.getString("id") }) { index, entry ->
                        val workId = entry.getString("id")
                        val seconds by produceState<Long?>(null, workId) {
                            value = withContext(Dispatchers.IO) { store.detailResume(playlist.source, workId)?.position }
                        }
                        ListItem(headlineContent = { Text(entry.getString("title")) },
                            leadingContent = { Text((index + 1).toString(), Modifier.widthIn(min = 24.dp)) },
                            supportingContent = seconds?.let { time -> { Text(playlistTime(time)) } },
                            colors = ListItemDefaults.colors(
                                containerColor = if (workId == id) colors.secondaryContainer else colors.surfaceContainerHigh,
                                headlineColor = if (workId == id) colors.onSecondaryContainer else colors.onSurface,
                                leadingIconColor = if (workId == id) colors.onSecondaryContainer else colors.onSurfaceVariant),
                            modifier = Modifier.heightIn(min = 64.dp).clickable { dismiss(); select(entry) })
                    }
                }
            }
        }
        if (LocalConfiguration.current.screenWidthDp >= 720) Dialog(onDismissRequest = dismiss) {
            // 宽窗队列吸附在末端，仍沿用系统对话框的返回键、点空白关闭和焦点行为。
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            DisposableEffect(window) {
                val previous = window?.attributes?.gravity
                window?.setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
                onDispose { if (window != null && previous != null) window.setGravity(previous) }
            }
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) { content() }
        } else ModalBottomSheet(onDismissRequest = dismiss, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            content()
        }
    }
}
