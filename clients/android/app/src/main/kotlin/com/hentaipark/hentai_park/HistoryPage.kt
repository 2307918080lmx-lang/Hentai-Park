package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.park_ffi.HistoryPosition
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.ProgressStore
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun HistoryPage(store: ProgressStore, prefs: ReaderPreferences, works: List<LibraryWork>,
    sites: List<JSONObject>, initialDomain: String, revision: Int, initialDomains: Set<String>?, resume: (LibraryWork) -> Unit,
    details: (LibraryWork) -> Unit, changed: () -> Unit, back: () -> Unit) {
    var positions by remember { mutableStateOf<List<HistoryPosition>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var domain by rememberSaveable { mutableStateOf(initialDomain) }
    var inheritedScope by rememberSaveable { mutableStateOf(initialDomains!=null) }
    var site by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }
    val translating = translation.enabled(prefs)
    var confirming by remember { mutableStateOf<List<HistoryPosition>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(store, revision, reload) {
        failed = false
        try { positions = withContext(Dispatchers.IO) { store.historyPositions() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val byId = remember(works) { works.associateBy { it.source to it.workId } }
    val manifests = remember(sites) { sites.associateBy { it.optString("key") } }
    fun name(key: String) = manifests[key]?.optString("name")?.takeIf { it.isNotBlank() } ?: key
    fun category(row: LibraryWork) = row.contentDomain ?: manifests[row.source]?.optString("category")
    val visibleScope = remember(positions, byId, manifests, domain, site, inheritedScope, initialDomains) {
        positions.orEmpty().mapNotNull { p -> byId[p.source to p.work]?.let { row ->
            val matches = if (site.isNotEmpty()) site == p.source else domain.isEmpty() || category(row) == domain
            if (matches && (!inheritedScope || initialDomains==null || category(row) in initialDomains)) row to p else null
        } }
    }
    val term = query.trim()
    val visible = remember(visibleScope, term) {
        if (term.isEmpty()) visibleScope else visibleScope.filter { it.first.title.contains(term, ignoreCase = true) }
    }
    fun id(p: HistoryPosition) = p.source + ":" + p.work
    // 保留可恢复的选择顺序，用集合查找，避免全选后每行都扫描整个选中列表。
    val selectedIds = remember(selected) { selected.toHashSet() }
    val chosen = remember(visible, selectedIds) {
        if (selectedIds.isEmpty()) emptyList()
        else visible.mapNotNull { (_, p) -> p.takeIf { id(it) in selectedIds } }
    }
    fun cancelSelection() { selecting = false; selected = arrayListOf() }
    fun toggle(p: HistoryPosition) {
        selecting = true
        selected = ArrayList(if (id(p) in selected) selected - id(p) else selected + id(p))
    }
    fun remove(targets: List<HistoryPosition>) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.removeHistoryPositions(targets) }
                confirming = null; saveFailed = false; cancelSelection(); changed()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { saveFailed = true; confirming = targets }
            finally { saving = false }
        }
    }
    fun read(row: LibraryWork, p: HistoryPosition) {
        if (p.pageCount > 0 || p.position != null || row.media in setOf("video", "voice")) resume(row) else details(row)
    }
    BackHandler(selecting) { cancelSelection() }
    val locale = remember(prefs.language) { prefs.language.takeIf { it.isNotBlank() }?.let(Locale::forLanguageTag) ?: Locale.getDefault() }
    val dates = remember(locale) { DateFormat.getDateInstance(DateFormat.MEDIUM, locale) }
    val times = remember(locale) { java.text.SimpleDateFormat("HH:mm", locale) }
    Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.iconEdge), verticalAlignment = Alignment.CenterVertically) {
        if (selecting) {
            val all = visible.isNotEmpty() && chosen.size == visible.size
            IconButton(onClick=::cancelSelection) { Icon(painterResource(R.drawable.close_action), prefs.tr("取消选择")) }
            ParkBarTitle(prefs.tr("已选 {value0}", mapOf("value0" to chosen.size.toString())))
            ParkTool(prefs.tr(if (all) "取消全选" else "全选"), enabled=visible.isNotEmpty()) {
                selected = if (all) arrayListOf() else visible.mapTo(ArrayList(visible.size)) { id(it.second) }
            }
        } else {
            ParkBackButton(prefs, onClick=back)
            ParkBarTitle(prefs.tr("历史"))
            PageTranslationAction(prefs, translation, true) { translation = it }
            IconButton(onClick = { selecting = true }, enabled = visible.isNotEmpty()) { Icon(painterResource(R.drawable.select_action), prefs.tr("选择记录")) }
            IconButton(onClick = { scope.launch { prefs.setHistoryGridDisplay(!prefs.historyGrid) } }) {
                Icon(painterResource(if (prefs.historyGrid) R.drawable.list_action else R.drawable.grid_action), prefs.tr(if (prefs.historyGrid) "切换为列表" else "切换为网格"))
            }
            IconButton(onClick = { clearing = true; saveFailed = false; confirming = visibleScope.map { it.second } }) { Icon(painterResource(R.drawable.delete_action), prefs.tr("清空历史")) }
        }
    }
    if (!selecting) ParkSearchInput(query, { query=it }, prefs.tr("搜索历史"), Modifier.fillMaxWidth().padding(horizontal=16.dp, vertical=6.dp))
    val domains = remember(prefs.domainOrder) { uniffi.park_ffi.discoveryDomains(prefs.domainOrder, "all", "all") }
    val sources = remember(works, manifests, domain) {
        (works.filter { domain.isEmpty() || category(it) == domain }.map { it.source } +
            sites.filter { domain.isEmpty() || it.optString("category") == domain }.map { it.optString("key") }).distinct().sortedBy(::name)
    }
    val domainChoices = remember(prefs, domains) { listOf("" to prefs.tr("全部域")) + domains.map { it to prefs.tr(domainNames[it] ?: it) } }
    val sourceChoices = remember(prefs, sources, manifests) { listOf("" to prefs.tr("全部站点")) + sources.map { it to name(it) } }
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HistoryScopeMenu(prefs.tr(domainNames[domain] ?: "全部域"), domain.isNotEmpty(), domainChoices) {
            inheritedScope=false;domain = it; site = ""; cancelSelection()
        }
        HistoryScopeMenu(if (site.isEmpty()) prefs.tr("全部站点") else name(site), site.isNotEmpty(), sourceChoices) {
            inheritedScope=false;site = it
            if (it.isNotEmpty()) domain = manifests[it]?.optString("category") ?: works.firstOrNull { row -> row.source == it }?.let(::category).orEmpty()
            cancelSelection()
        }
    }
    HorizontalDivider(Modifier.padding(horizontal=16.dp), color=MaterialTheme.colorScheme.outlineVariant)
    Column(Modifier.fillMaxSize()) {
        if (failed) TextButton(onClick = { reload++ }) { Text(prefs.tr("重试")) }
        else if (positions == null) CircularProgressIndicator()
        else if (visible.isEmpty()) Text(prefs.tr(if (query.isBlank()) "暂无浏览记录" else "没有匹配的记录"), Modifier.padding(16.dp))
        val list = rememberLazyListState()
        if (visible.isNotEmpty()) BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val grid = prefs.historyGrid
            val columns = when {
                !grid -> 1
                prefs.gridColumns in 2..4 -> prefs.gridColumns
                else -> ((maxWidth - 16.dp * 2 + 10.dp) / (112.dp + 10.dp)).toInt().coerceAtLeast(1)
            }
            PreserveWorkAnchor(list, columns, visible.size, state = remember(list) { WorkAnchorState() })
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize(),
                contentPadding = if (grid) PaddingValues(16.dp) else PaddingValues(0.dp),
                verticalArrangement = Arrangement.spacedBy(if (grid) 10.dp else 0.dp),
            ) {
                if (grid) {
                    items((visible.size + columns - 1) / columns) { index ->
                        val start = index * columns
                        val group = visible.subList(start, minOf(start + columns, visible.size))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            for ((row, p) in group) key(id(p)) {
                                Column(Modifier.weight(1f).combinedClickable(
                                    onClick = { if (selecting) toggle(p) else read(row, p) },
                                    onLongClick = { toggle(p) },
                                )) {
                                    Box {
                                        LibraryCover(store, row, prefs, Modifier.fillMaxWidth().aspectRatio(PORTRAIT_COVER_ASPECT))
                                        if (selecting) Checkbox(id(p) in selectedIds, { toggle(p) })
                                    }
                                    RemoteText(row.title, translating && row.source != "local", prefs, MaterialTheme.typography.bodyMedium)
                                    Text(name(row.source), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                } else {
                    itemsIndexed(visible, key = { _, item -> id(item.second) }) { index, (row, p) ->
                        // 日期归入当日首个记录，列表与网格切换时作品序号保持一致。
                        val previous = visible.getOrNull(index - 1)?.second?.timeMs
                        val day = remember(dates, p.timeMs, previous) {
                            dates.format(Date(p.timeMs)).takeUnless { previous != null && it == dates.format(Date(previous)) }
                        }
                        if (day != null) {
                            Text(day, Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.labelLarge)
                        }
                        val swipe = rememberSwipeToDismissBoxState(confirmValueChange = { value ->
                            if (value == SwipeToDismissBoxValue.EndToStart && !saving) { clearing = false; remove(listOf(p)) }
                            false
                        })
                        SwipeToDismissBox(swipe, backgroundContent = { Box(Modifier.fillMaxSize().padding(20.dp),contentAlignment = Alignment.CenterEnd) { Icon(painterResource(R.drawable.delete_action), null) } },
                            enableDismissFromStartToEnd = false, enableDismissFromEndToStart = !selecting && !saving) {
                            ListItem(headlineContent = { RemoteText(row.title,translating && row.source != "local",prefs,MaterialTheme.typography.bodyMedium) },
                                leadingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (selecting) Checkbox(id(p) in selectedIds,{ toggle(p) })
                                        if (row.media != "novel") LibraryCover(store,row,prefs,Modifier.size(48.dp,66.dp))
                                    }
                                }, supportingContent = {
                                    val fraction = if (p.pageCount > 0) ((row.historyPage+1).toFloat()/p.pageCount).coerceIn(0f,1f) else 0f
                                    val progress = if (row.media == "novel") "${(fraction*100).toInt()}%" else "${row.historyPage+1}/${p.pageCount}"
                                    Text(listOfNotNull(times.format(Date(p.timeMs)),p.chapterTitle,
                                        progress.takeIf { p.pageCount > 0 }, p.position?.let { "%d:%02d".format(it/60,it%60) },name(row.source)).joinToString(" · "),
                                        maxLines=1,overflow=TextOverflow.Ellipsis)
                                    if (fraction>0) LinearProgressIndicator(progress={fraction}, modifier=Modifier.fillMaxWidth())
                                }, trailingContent = {
                                    if (!selecting) IconButton(onClick = { read(row,p) }) { Icon(painterResource(R.drawable.play_action),prefs.tr("继续")) }
                                }, modifier = Modifier.combinedClickable(onClick={ if(selecting) toggle(p) else details(row) },onLongClick={toggle(p)}))
                        }
                    }
                }
            }
            if (!selecting) WorkScrollToTop(list, prefs, columns, visible.size, hideWhenIdle = !grid)
        }
        if (selecting) Button(enabled = chosen.isNotEmpty() && !saving, onClick = { clearing = false; saveFailed = false; confirming = chosen },
            modifier = Modifier.fillMaxWidth().padding(horizontal = ParkGap.page, vertical = ParkGap.m)) { Text(prefs.tr("移除 {value0} 项",mapOf("value0" to chosen.size.toString()))) }
    }
    confirming?.let { targets ->
        val label = if (site.isNotEmpty()) name(site) else prefs.tr(domainNames[domain] ?: "全部域")
        AlertDialog(onDismissRequest = { if (!saving) confirming = null },
            title = { Text(if (clearing) prefs.tr("清空历史记录？") else prefs.tr("移除 {value0} 项？",mapOf("value0" to targets.size.toString()))) },
            text = { Text(if (saveFailed) prefs.tr("保存失败，请重试") else if (clearing) prefs.tr("仅清空“{scope}”的浏览与阅读位置记录，章节已读状态保留。",mapOf("scope" to label))
                else prefs.tr("从继续阅读与历史中移除，章节的已读状态会保留。")) },
            confirmButton = { TextButton(enabled = !saving, onClick = { remove(targets) }) { Text(prefs.tr(if (saveFailed) "重试" else if (clearing) "清空" else "移除")) } },
            dismissButton = { TextButton(enabled = !saving, onClick = { confirming = null }) { Text(prefs.tr("取消")) } })
    }
}

@Composable
private fun HistoryScopeMenu(label: String, active: Boolean, choices: List<Pair<String,String>>, change: (String)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ParkMenuChip(label, active, { expanded = true })
        DropdownMenu(expanded, onDismissRequest={expanded=false}) {
            choices.forEach { (key,name) -> DropdownMenuItem(text={Text(name)}, onClick={expanded=false;change(key)}) }
        }
    }
}
