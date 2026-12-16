package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import org.json.JSONObject

@Composable
internal fun SiteBrowseActions(
    prefs: ReaderPreferences, busy: Boolean, feedPage: Boolean, article: Boolean, listMode: Boolean,
    showBlocked: Boolean, supportsPreviews: Boolean, hidePreviews: Boolean,
    refresh: () -> Unit, toggleLayout: () -> Unit, toggleBlocked: () -> Unit, togglePreviews: () -> Unit,
    choosePage: () -> Unit, scrollUp: () -> Unit, translate: () -> Unit, settings: (() -> Unit)?,
) {
    IconButton(enabled = !busy, onClick = refresh) {
        Icon(painterResource(R.drawable.refresh_action), prefs.tr("刷新"))
    }
    if (feedPage) {
        if (!article) {
            IconButton(onClick = toggleLayout) {
                Icon(
                    painterResource(if (listMode) R.drawable.grid_action else R.drawable.list_action),
                    prefs.tr(if (listMode) "切换为卡片" else "切换为单行列表"),
                )
            }
        }
        var open by remember { mutableStateOf(false) }
        Box {
            IconButton(onClick = { open = true }) {
                Icon(painterResource(R.drawable.more_action), prefs.tr("更多"))
            }
            DropdownMenu(open, { open = false }) {
                if (settings != null) DropdownMenuItem(
                    text = { Text(prefs.tr("站点设置")) },
                    onClick = { open = false; settings() },
                )
                DropdownMenuItem(
                    text = { Text(prefs.tr(if (showBlocked) "隐藏已屏蔽内容" else "显示已屏蔽内容")) },
                    onClick = { toggleBlocked(); open = false },
                )
                if (supportsPreviews) {
                    DropdownMenuItem(
                        text = { Text(prefs.tr(if (hidePreviews) "显示仅供预览的作品" else "隐藏仅供预览的作品")) },
                        onClick = { togglePreviews(); open = false },
                    )
                }
                DropdownMenuItem(
                    text = { Text(prefs.tr("内容翻译")) },
                    onClick = { open = false; translate() },
                )
                DropdownMenuItem(
                    text = { Text(prefs.tr("跳转指定页")) },
                    enabled = !busy,
                    onClick = { choosePage(); open = false },
                )
                DropdownMenuItem(
                    text = { Text(prefs.tr("回到顶部")) },
                    onClick = { open = false; scrollUp() },
                )
            }
        }
    }
}

/** Keep distinct charts. A site may also publish the very same feed in the global rankings. */
internal fun JSONObject.mirrorsFeed(feed: JSONObject): Boolean =
    optString("kind", "work") == "work" && optString("feed") == feed.optString("key") &&
        optString("key") == feed.optString("key") && optString("label") == feed.optString("label")

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SiteNavigation(
    tabs: List<Pair<Boolean, JSONObject>>, activeFeed: String?, ranking: Boolean,
    label: (String) -> String, select: (Boolean, String) -> Unit,
    tools: @Composable () -> Unit,
) {
    val scale = LocalConfiguration.current.fontScale
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page)) {
        val separate = maxWidth < 320.dp * scale
        val toolWidth = maxWidth * 0.54f
        @Composable
        fun Tabs(modifier: Modifier) {
            Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(ParkGap.m),
                verticalAlignment = Alignment.CenterVertically) {
                for ((rank, tab) in tabs) {
                    val key = tab.getString("key")
                    ParkTab(label(tab.optString("label", key)), rank == ranking && key == activeFeed) {
                        select(rank, key)
                    }
                }
            }
        }
        Column {
            if (separate || tabs.isEmpty()) {
                if (tabs.isNotEmpty()) Tabs(Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.xs)) { tools() }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                    Tabs(Modifier.weight(1f))
                    FlowRow(Modifier.widthIn(max = toolWidth), horizontalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                        tools()
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}
