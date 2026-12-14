package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class WorkAnchor(val index: Int, val offset: Int)

private fun LazyListLayoutInfo.firstWork(columns: Int, count: Int, headers: Int): WorkAnchor? {
    var partial: WorkAnchor? = null
    for (row in visibleItemsInfo) {
        val index = (row.index - headers) * columns
        if (index !in 0 until count || row.offset >= viewportEndOffset || row.offset + row.size <= viewportStartOffset) continue
        if (row.offset >= viewportStartOffset && row.offset + row.size <= viewportEndOffset) {
            return WorkAnchor(index, row.offset)
        }
        if (partial == null) partial = WorkAnchor(index, row.offset)
    }
    return partial
}

/** 列表与网格都以作品序号定位。换列只改变行号，屏幕上的纵向位置尽量保持不变。 */
internal class WorkAnchorState {
    private var columns = 0
    private var headers = 0
    private var last: WorkAnchor? = null

    fun reset() {
        columns = 0
        last = null
    }

    fun update(list: LazyListState, newColumns: Int, count: Int, newHeaders: Int) {
        if (columns > 0 && (columns != newColumns || headers != newHeaders) && list.canScrollBackward) {
            val layout = list.layoutInfo
            // 网格切回列表时，只要用户没有滚动，仍以之前选中的那一项为准。
            val anchor = last?.takeIf { previous ->
                previous.index < count && layout.visibleItemsInfo.any {
                    it.index == headers + previous.index / columns && it.offset == previous.offset
                }
            } ?: layout.firstWork(columns, count, headers)
            if (anchor != null) {
                list.requestScrollToItem(newHeaders + anchor.index / newColumns, -anchor.offset)
            }
            last = anchor
        }
        columns = newColumns
        headers = newHeaders
    }
}

@Composable
internal fun PreserveWorkAnchor(
    list: LazyListState, columns: Int, count: Int, headerCount: Int = 0,
    state: WorkAnchorState = remember(list) { WorkAnchorState() },
) {
    SideEffect { state.update(list, columns, count, headerCount) }
}

@Composable
internal fun BoxScope.WorkScrollToTop(
    list: LazyListState, prefs: ReaderPreferences, columns: Int, count: Int, headerCount: Int = 0,
    hideWhenIdle: Boolean = false,
) {
    val position by remember(list, columns, count, headerCount) {
        derivedStateOf {
            if (list.firstVisibleItemIndex - headerCount < maxOf(3, 8 / columns)) null
            else list.layoutInfo.firstWork(columns, count, headerCount)?.index
        }
    }
    val index = position ?: return
    val scope = rememberCoroutineScope()
    val scrolling = list.isScrollInProgress
    var expanded by remember(list) { mutableStateOf(true) }
    LaunchedEffect(list, scrolling) {
        if (!scrolling) delay(1600)
        expanded = scrolling
    }
    if (hideWhenIdle && !expanded) return
    val goUp = prefs.tr("回到顶部")
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Surface(
        onClick = {
            scope.launch {
                if (motionAllowed()) list.animateScrollToItem(0) else list.scrollToItem(0)
            }
        },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 1.dp,
        modifier = Modifier.align(Alignment.BottomEnd).padding(ParkGap.page),
    ) {
        Row(
            Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = ParkGap.m),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ParkGap.xs, Alignment.CenterHorizontally),
        ) {
            Icon(painterResource(R.drawable.back_action), goUp,
                Modifier.size(20.dp).rotate(if (rtl) -90f else 90f))
            if (expanded) Text("${index + 1} / $count", style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}
