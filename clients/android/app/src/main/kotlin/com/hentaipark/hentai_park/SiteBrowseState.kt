package com.hentaipark.hentai_park

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod

/** 只在当前站点路由内保留最近使用的页签。查询结果、游标和原始作品不写入系统状态。 */
internal class SiteBrowseTabs {
    private val recent = LinkedHashMap<Pair<BrowseMethod, String>, SiteBrowseTab>(8, 0.75f, true)

    fun select(method: BrowseMethod, feed: String): SiteBrowseTab {
        val tab = recent.getOrPut(method to feed) { SiteBrowseTab() }
        if (recent.size > 8) recent.remove(recent.keys.first())
        return tab
    }
}

internal class SiteBrowseTab {
    var filters: String? = null
    var optionsReady = false
    var voiceForm = "all"
    var voiceLanguage = "all"
    var pages: SiteBrowsePages? = null
}

internal class SiteBrowsePages(val filters: String, val keywords: KeywordPages) {
    var list: LazyListState? = null
    val anchor = WorkAnchorState()
    val rows = mutableStateListOf<JSONObject>()
    private val seen = mutableSetOf<String>()
    var aspect by mutableStateOf<Float?>(null)
        private set
    val page = mutableIntStateOf(1)
    val cursor = mutableStateOf<String?>(null)
    val offset = mutableIntStateOf(0)
    val more = mutableStateOf(false)
    val busy = mutableStateOf(true)
    val problem = mutableStateOf<String?>(null)
    val retry = mutableIntStateOf(0)
    val delivered = mutableStateOf<Pair<Int, Int>?>(null)
    val jumpTarget = mutableStateOf<Int?>(null)
    val totalPages = mutableStateOf<Int?>(null)
    private val visitedCursors = mutableSetOf<String>()
    var emptyPages by mutableIntStateOf(0)

    // 续页只处理本批内容，首批非空结果定下比例。刷新失败时仍沿用原列表和画框。
    fun merge(fresh: List<JSONObject>, replace: Boolean, kind: String): List<JSONObject> {
        if (replace) {
            seen.clear()
            rows.clear()
            aspect = null
            anchor.reset()
        }
        val added = fresh.filter { row ->
            seen.add(row.optString("id").ifBlank { row.optString("workId").ifBlank { row.toString() } })
        }
        if (aspect == null && added.isNotEmpty()) aspect = siteGridAspect(added, kind)
        rows.addAll(added)
        return added
    }

    fun restart(target: Int) {
        if (busy.value) return
        page.intValue = 1
        cursor.value = null
        offset.intValue = 0
        emptyPages = 0
        keywords.reset()
        totalPages.value = null
        problem.value = null
        visitedCursors.clear()
        jumpTarget.value = target
        busy.value = true
        retry.intValue++
    }

    fun acceptCursor(value: Any?, required: Boolean): Boolean = when {
        value == null || value === JSONObject.NULL -> !required
        value is String || value is Number -> value.toString().let { it.isNotBlank() && visitedCursors.add(it) }
        else -> false
    }

    fun advance(manual: Boolean = false) {
        if (busy.value || !more.value || problem.value != null || jumpTarget.value != null) return
        if (manual) emptyPages = 0
        if (emptyPages >= 4) return
        busy.value = true
        page.intValue++
    }
}

internal const val SITE_FOOTER = "site-footer"

@Composable
internal fun SiteLoadMore(pages: SiteBrowsePages, list: LazyListState, prefs: ReaderPreferences, active: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    val paused = pages.emptyPages >= 4
    if (active && !paused) {
        // LazyColumn 会提前组合页脚。等实际进入视口、路由可用且未被对话框盖住再请求。
        LaunchedEffect(pages, list, lifecycle, window, pages.page.intValue, pages.retry.intValue) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                snapshotFlow {
                    val layout = list.layoutInfo
                    window.isWindowFocused && layout.visibleItemsInfo.any {
                        it.key == SITE_FOOTER && it.offset < layout.viewportEndOffset &&
                            it.offset + it.size > layout.viewportStartOffset
                    }
                }.first { it }
                pages.advance()
            }
        }
    }
    Box(Modifier.fillMaxWidth().padding(vertical = ParkGap.s), contentAlignment = Alignment.Center) {
        OutlinedButton(onClick = { pages.advance(manual = true) }) {
            Text(prefs.tr(if (paused) "继续加载" else "加载更多"))
        }
    }
}

@Composable
internal fun SiteBrowseSkeleton(prefs: ReaderPreferences, grid: Boolean, columns: Int, aspect: Float, live: Boolean) {
    val color = MaterialTheme.colorScheme.surfaceContainerHigh
    val label = prefs.tr("加载中…")
    // 占位与真实列表分开，避免系统恢复的滚动位置被尚未返回的空列表重置。
    LazyColumn(Modifier.fillMaxSize().semantics { contentDescription = label }, userScrollEnabled = false) {
        if (grid) {
            items(5) {
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = ParkGap.s)) {
                    val width = (maxWidth - ParkGap.page * 2 - ParkGap.s * (columns - 1)) / columns
                    ShelfSkeletonRow(aspect, width.coerceAtLeast(1.dp), columns, showTextLines = !live)
                }
            }
        } else {
            items(10) {
                Column(Modifier.fillMaxWidth().padding(ParkGap.page), verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                    Box(Modifier.fillMaxWidth(0.86f).height(16.dp).background(color, RoundedCornerShape(4.dp)))
                    Box(Modifier.fillMaxWidth(0.48f).height(12.dp).background(color, RoundedCornerShape(4.dp)))
                }
            }
        }
    }
}
