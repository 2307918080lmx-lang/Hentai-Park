package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal class HomeShelves {
    var catalog by mutableStateOf<List<JSONObject>?>(null)
    var failed by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
    val previews = mutableStateMapOf<String,HomeFeed>()
    var showBlocked by mutableStateOf(false)
    var translation by mutableStateOf(PageTranslation.Default)
}

private fun JSONArray?.names(): List<String> = buildList {
    val values = this@names ?: return@buildList
    for (i in 0 until values.length()) when (val value = values.opt(i)) {
        is String -> add(value)
        is JSONObject -> add(value.optString("name"))
    }
}.filter(String::isNotBlank)

internal fun JSONObject.filterTags(): List<String> = buildList {
    for (key in listOf("tags", "tagGroups")) {
        val values = optJSONArray(key) ?: continue
        for (i in 0 until values.length()) when (val tag = values.opt(i)) {
            is String -> add(tag)
            is JSONObject -> {
                val namespace = tag.optString("namespace")
                val names = tag.optJSONArray("tags")?.names() ?: listOf(tag.optString("name"))
                for (name in names.filter(String::isNotBlank)) add(if (namespace.isEmpty()) name else "$namespace:$name")
            }
        }
    }
}.distinct()

internal fun JSONObject.filterAuthors(): List<String> = buildList {
    addAll(optJSONArray("authors").names())
    for (key in listOf("uploader", "author")) (opt(key) as? String)?.let(::add)
    for (group in optJSONArray("tagGroups").objects()) if (group.optString("namespace") in setOf("artist","author","group"))
        addAll(group.optJSONArray("tags").names())
}.filter(String::isNotBlank).distinct()

internal fun ContentFilter.matchItem(source: String, item: JSONObject): String? =
    workMatch(source,item.optString("id"),item.optString("title"),item.filterTags(),item.filterAuthors())

@Composable
internal fun LoadHomeSites(home: HomeShelves, prefs: ReaderPreferences, active: Boolean) {
    val context = LocalContext.current
    LaunchedEffect(home, active, home.revision) {
        if (!active || home.catalog != null) return@LaunchedEffect
        home.failed = false
        try {
            home.catalog = sourceCall(context,prefs.proxy) { s,r -> JSONArray(s.discoverySources(r)).objects() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { home.failed = true }
    }
}

internal fun LazyListScope.homeShelves(home: HomeShelves, store: ProgressStore, prefs: ReaderPreferences,
                                      domain: String, active: Boolean, progress: WorkCardProgress, changed: () -> Unit,
                                      enter: (String) -> Unit, open: (String,JSONObject?) -> Unit,
                                      directory: () -> Unit) {
    val catalog = home.catalog
    if (catalog == null) {
        item { if (home.failed) Failure("站点加载失败，请重试",prefs::tr) { home.revision++ } else LinearProgressIndicator(Modifier.fillMaxWidth()) }
        return
    }
    val domains = if (domain.isEmpty()) prefs.homeDomains.filter { prefs.homeCategories.isEmpty() || it in prefs.homeCategories } else listOf(domain)
    val ordered = prefs.displayOrder.apply(catalog)
    val configurable = ordered.filter { it.optBoolean("feed") || it.optBoolean("subscription") }
        .groupBy { it.optString("category") }
    val grouped = ordered.filter { site ->
        !site.optBoolean("rankingOnly") && !site.optBoolean("metadata") && !site.optBoolean("reverseOnly") &&
            !site.optBoolean("unavailable") && (prefs.dataSaver || site.optBoolean("feed") || site.optBoolean("subscription"))
    }.groupBy { it.optString("category") }
    var count = 0
    for (category in domains) {
        val sites = grouped[category].orEmpty()
        if (sites.isEmpty()) continue
        val expanded = category in prefs.expandedDomains
        if (domain.isEmpty()) item(key="domain/$category", contentType = "domain") {
            Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = prefs.tr(domainNames.getValue(category)),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val choices = configurable[category].orEmpty()
                    if (choices.isNotEmpty()) FeaturedSite(home, prefs, choices)
                    if (sites.size > 1) ShelfToggle(prefs, category, true, expanded)
                    ParkTool(prefs.tr("进入域")) { enter(category) }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
            }
        }
        val visible = if (domain.isNotEmpty() || expanded) sites else sites.take(1)
        items(visible, key={ "site/"+it.getString("key") }, contentType = { "site" }) { site ->
            HomeShelf(home,store,prefs,site,active,progress,changed,open)
        }
        count += visible.size
    }
    if (count == 0) item {
        val enabled = ordered.any { site ->
            site.optString("category") in domains && !site.optBoolean("rankingOnly") &&
                !site.optBoolean("metadata") && !site.optBoolean("reverseOnly") && !site.optBoolean("unavailable")
        }
        LibraryEmptyState(prefs, R.drawable.nav_discovery,
            if (enabled) "暂时没有内容" else if (domain.isEmpty()) "还没有启用的站点" else "这个分类还没有启用的站点",
            if (enabled) "可切换分类，或通过站点入口浏览和搜索" else "在站点管理中启用或安装站点") {
            Button(onClick = directory) { Text(prefs.tr(if (enabled) "站点" else "查看全部")) }
        }
    }
}

@Composable
private fun FeaturedSite(home: HomeShelves, prefs: ReaderPreferences, sites: List<JSONObject>) {
    var choosing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    IconButton(onClick={choosing=true}) {
        Icon(
            painterResource(R.drawable.tune),
            prefs.tr("选择展示站点"),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (!choosing) return
    AlertDialog(onDismissRequest={if(!saving) choosing=false}, title={Text(prefs.tr("选择展示站点"))}, text={
        Column {
            if (failed) Text(prefs.tr("保存失败，请重试"))
            LazyColumn {
                items(sites,key={it.getString("key")}) { site ->
                    val id = site.getString("key")
                    Row(Modifier.fillMaxWidth().clickable(enabled=!saving) {
                        saving=true
                        scope.launch {
                            try {
                                val first = home.catalog.orEmpty().first { it.optString("category") == site.optString("category") }
                                sourceCall(context,prefs.proxy) { s,r -> s.movePlugin(id,first.getString("key"),false,r) }
                                prefs.displayOrder.clear()
                                home.catalog=null
                                home.revision++
                                choosing=false
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { failed=true }
                            finally { saving=false }
                        }
                    }.padding(vertical=8.dp), verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(site === sites.first(),onClick=null)
                        Text(site.optString("name",id),Modifier.padding(start=12.dp))
                    }
                }
            }
        }
    },confirmButton={TextButton(enabled=!saving,onClick={choosing=false}) { Text(prefs.tr("取消")) }})
}

@Composable
private fun ShelfToggle(prefs: ReaderPreferences, id: String, domain: Boolean, selected: Boolean,
                        siteName: String = "") {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val action = if (domain) {
        if (selected) "收起为仅显示首个站点" else "展开域内全部站点"
    } else if (selected) "隐藏该站点的作品并停止自动加载" else "显示该站点的作品并自动加载"
    val run = {
        saving = !domain
        val targetVisible = !selected
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                prefs.toggleHomeSection(id, domain)
                failed = false
                if (!domain) {
                    val toastText = prefs.tr(
                        if (targetVisible) "显示该站点的作品并自动加载"
                        else "隐藏该站点的作品并停止自动加载"
                    )
                    android.widget.Toast.makeText(context, toastText, android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (_: StorageException) {
                failed = true
            } finally {
                saving = false
            }
        }
        Unit
    }
    if (domain) {
        ParkTool(prefs.tr(if (selected) "收起" else "展开"), enabled = !saving, onClick = run)
    } else {
        IconButton(onClick = run, enabled = !saving) {
            Icon(
                painterResource(if (selected) R.drawable.visibility else R.drawable.visibility_off),
                "$siteName · ${prefs.tr(action)}",
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (failed) Text(prefs.tr("保存失败，请重试"), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun HomeShelf(home: HomeShelves, store: ProgressStore, prefs: ReaderPreferences, site: JSONObject,
                      active: Boolean, progress: WorkCardProgress, changed: () -> Unit, open: (String,JSONObject?) -> Unit) {
    val id = site.getString("key")
    val name = site.optString("name", id)
    val visible = id !in prefs.hiddenHomeSources
    val arguments = remember(site) { site.entryArguments() }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = ParkGap.page, end = ParkGap.iconEdge),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).clickable(role = Role.Button) { open(id, null) }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.clearAndSetSemantics {}) { SiteMark(id, site, prefs, 20.dp) }
            Text(
                text = name,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(prefs.tr("进入"), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(painterResource(R.drawable.settings_next), null, Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!prefs.dataSaver && arguments != null) ShelfToggle(prefs, id, false, visible, name)
    }
    LaunchedEffect(visible) { if (!visible) home.previews.remove(id) }
    if (prefs.dataSaver || !visible || arguments == null) return
    val context = LocalContext.current
    val session = remember(home, id, arguments, prefs.proxy, home.revision) {
        home.previews[id]?.takeIf { it.arguments == arguments && it.proxy == prefs.proxy }
            ?: HomeFeed(arguments, prefs.proxy, store.takeUnless { prefs.incognito }).also { home.previews[id] = it }
    }
    val position = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val siteReader = rememberSiteReader(prefs)
    suspend fun load(retry: Boolean = false) {
        session.load(context, id, retry, siteReader) {
            // 实时首屏重排后，未滑动过的列表应从新首项开始，不能追随旧首项滚到尾部。
            if (!position.isScrollInProgress && !position.canScrollBackward) position.requestScrollToItem(0)
        }
    }
    val retry = { scope.launch { load(retry = true) }; Unit }
    val rows by remember(session,home.showBlocked,prefs.filterJson) {
        derivedStateOf {
            if (home.showBlocked || !prefs.hasBlockRules) session.items.toList()
            else prefs.contentFilter().use { filter -> session.items.filter { filter.matchItem(id,it)==null } }
        }
    }
    LaunchedEffect(session,active,home.showBlocked,prefs.filterJson) {
        if (!active) return@LaunchedEffect
        var fills = 0
        var first = -1
        var refreshRequested = false
        snapshotFlow {
            val layout = position.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            val nearEnd = rows.isEmpty() || (last != null && last.index >= rows.lastIndex &&
                last.offset + last.size - layout.viewportEndOffset < layout.viewportSize.width / 2)
            // A whole page can be hidden by filters. Count raw progress so the
            // bounded fill below can still advance to the next visible page.
            Triple(position.firstVisibleItemIndex, session.items.size, nearEnd)
        }.collect { (index,_,nearEnd) ->
            if (index != first) { first=index; fills=0 }
            // Refresh a restored snapshot once, independently of tail pagination.
            if (!refreshRequested && session.needsRefresh && !session.loading) {
                refreshRequested = true
                load()
                return@collect
            }
            if (nearEnd && fills < 3) { fills++; load() }
        }
    }
    var images by remember(session) { mutableStateOf<SourceImages?>(null) }
    val needsImages by remember(session) {
        derivedStateOf { session.items.any { it.optString("cover").startsWith("https://") } }
    }
    LaunchedEffect(session,active,needsImages) {
        if (!active || !needsImages) return@LaunchedEffect
        try {
            receiveHandle(context,prefs.proxy,{ s,r -> s.sourceImages(id,store,r) }) { images=it }
            awaitCancellation()
        } catch (e: CancellationException) { throw e }
        catch (_: SourceFailure) { images=null }
        finally { images?.close(); images=null }
    }
    if (rows.isEmpty()) {
        when {
            session.error != null -> Failure(requireNotNull(session.error), prefs::tr, retry)
            session.restoring -> {
                // Avoid a flash for a fast local hit, not a blank shelf for a slow one.
                val reveal by produceState(false, session) {
                    delay(150)
                    value = true
                }
                WorkShelfSkeleton(site, prefs, reserveOnly = !reveal)
            }
            session.loading || (session.needsRefresh && !session.automaticPaused) -> WorkShelfSkeleton(site, prefs)
            else -> Failure("暂时没有内容", prefs::tr, retry)
        }
    } else {
        SiteWorkShelf(
            store = store, catalog = home.catalog.orEmpty(), progress = progress, changed = changed,
            openExisting = { source, work -> open(source, JSONObject().put("id", work)) },
            site = site,
            rows = rows,
            images = images,
            prefs = prefs,
            translated = home.translation.enabled(prefs),
            position = position,
            initialBatch = remember(session) { derivedStateOf { session.items.take(session.firstBatchSize) } }.value,
            tail = {
                if (session.more || session.error != null) item("tail/$id") {
                    Box(Modifier.width(104.dp).padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                        if (session.loading) CircularProgressIndicator(Modifier.size(24.dp))
                        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            session.error?.let { Text(prefs.tr(it), style = MaterialTheme.typography.bodySmall) }
                            OutlinedButton(onClick = retry) {
                                Text(prefs.tr(if (session.error == null) "加载更多" else "重试"))
                            }
                        }
                    }
                }
            },
        ) { open(id, it) }
    }
}

@Composable
internal fun WorkShelfSkeleton(site: JSONObject, prefs: ReaderPreferences, reserveOnly: Boolean = false) {
    val category = site.optString("category")
    val aspect = coverFrameAspect(site.optString("type"), category)
    val fontScale = LocalConfiguration.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        val columns = adaptiveGridColumns(maxWidth.value.toInt(), fontScale, prefs.gridColumns, aspect > 1f)
        val width = shelfWidth(maxWidth, columns)
        if (reserveOnly) {
            // 读取本地首屏时保留版位，避免显示骨架后立刻切回已有内容。
            val text = if (category == "live") 0.dp else 32.dp * fontScale
            Spacer(Modifier.height(width / aspect + text))
        } else ShelfSkeletonRow(aspect, width, columns, category != "live")
    }
}

private fun shelfWidth(available: Dp, columns: Int): Dp =
    ((available - ParkGap.page * 2 - ParkGap.s * (columns - 1)) / columns).coerceAtLeast(48.dp)

@Composable
internal fun SiteWorkShelf(
    store: ProgressStore,
    catalog: List<JSONObject>,
    progress: WorkCardProgress,
    changed: () -> Unit,
    openExisting: (String, String) -> Unit,
    site: JSONObject,
    rows: List<JSONObject>,
    images: SourceImages?,
    prefs: ReaderPreferences,
    translated: Boolean,
    initialBatch: List<JSONObject> = rows,
    position: LazyListState = rememberLazyListState(),
    tail: LazyListScope.() -> Unit = {},
    open: (JSONObject) -> Unit,
) {
    val configuration = LocalConfiguration.current
    val fontScale = configuration.fontScale
    val kind = site.optString("type")
    val category = site.optString("category")
    val live = category == "live"
    val source = site.getString("key")
    val shelfAspect = remember(initialBatch, kind) { siteGridAspect(initialBatch, kind) }
    var selected by remember(source) { mutableStateOf<JSONObject?>(null) }
    selected?.let { row ->
        BrowseWorkActions(store, prefs, site, catalog, row, progress, { selected = null }, changed, openExisting, open)
    }
    val translatedActive = translated && !live
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = adaptiveGridColumns(maxWidth.value.toInt(), fontScale, prefs.gridColumns, shelfAspect > 1f)
        val width = shelfWidth(maxWidth, columns)
        val titleStyle = if (shelfAspect > 1f && columns <= 2) {
            MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Serif)
        } else {
            MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Serif)
        }
        ShelfRow(
            state = position,
            modifier = Modifier.fillMaxWidth().pageGutter(),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
            verticalAlignment = Alignment.Top,
        ) {
            items(rows, key = { it.getString("id") }) { row ->
                val title = row.optString("title")
                val duration = row.optString("duration").ifBlank { row.optString("length") }
                val badge = if (live) "" else row.optString("badge")
                val origin = rememberCoverOrigin(source, row)
                Column(
                    modifier = Modifier
                        .width(width)
                        .combinedClickable(
                            onClick = { origin.capture(); open(row) },
                            onLongClick = { selected = row },
                        )
                        .padding(bottom = 4.dp),
                ) {
                    WorkCoverBox(
                        images = images,
                        url = row.optString("cover"),
                        title = title,
                        kind = kind,
                        prefs = prefs,
                        aspect = shelfAspect,
                        sourceBlurred = row.optBoolean("coverBlurred"),
                        live = live,
                        duration = duration,
                        badge = badge,
                        origin = origin,
                        favorite = progress.isFavorite(source, row.getString("id")),
                    )
                    if (!live) {
                        Spacer(Modifier.height(5.dp))
                        RemoteText(title, translatedActive, prefs, style = titleStyle, maxLines = 2, minLines = 2, cardTitle = true)
                        val meta = workCardMetadata(row, kind, category, prefs)
                        if (meta.isNotBlank()) Text(meta, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            tail()
        }
    }
}
