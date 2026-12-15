package com.hentaipark.hentai_park

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.ProgressStore

@Composable
internal fun RecentHistoryCards(store:ProgressStore,prefs:ReaderPreferences,rows:List<LibraryWork>,
    history:WorkCardProgress,sites:Map<String,JSONObject>,translated:Boolean,
    changed:()->Unit,openExisting:(String,String)->Unit,open:(LibraryWork,Boolean)->Unit) {
    val positions = history.positions
    var actions by remember { mutableStateOf<LibraryWork?>(null) }
    actions?.let { selected ->
        val work=rows.firstOrNull { it.source==selected.source && it.workId==selected.workId }
        val position=positions[selected.source to selected.workId]
        if(work==null || position==null) LaunchedEffect(selected) { actions=null }
        else WorkActions(store,prefs,work.source,work.workId,work.title,sites,
            changed={actions=null;changed()},dismiss={actions=null},details={actions=null;open(work,false)},
            openExisting={source,id->actions=null;openExisting(source,id)},position=position,initialFavorite=work.favorite)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val configuration = LocalConfiguration.current
        val phone = configuration.smallestScreenWidthDp < 600
        val fontScale = configuration.fontScale
        val minCardWidth = if (fontScale > 1.3f) 216.dp else 160.dp
        val width = ((maxWidth - ParkGap.page * 2 - ParkGap.s) / 2).coerceIn(minCardWidth, 250.dp)
        val colors = MaterialTheme.colorScheme
        val titleStyle = MaterialTheme.typography.titleSmall.copy(
            fontWeight = FontWeight.SemiBold,
        )
        val bodyStyle = MaterialTheme.typography.bodySmall
        val subtitleStyle = if (phone && fontScale <= 1f) {
            bodyStyle.copy(letterSpacing = (bodyStyle.letterSpacing.value + .15f).sp)
        } else {
            bodyStyle
        }
        fun isLandscape(row: LibraryWork): Boolean =
            row.media in setOf("video", "article") || row.contentDomain in setOf("video", "article", "live")
        fun playbackTime(row: LibraryWork): String? {
            if (row.media !in setOf("video", "voice")) return null
            val seconds = positions.getValue(row.source to row.workId).position ?: return null
            return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
            else "%d:%02d".format(seconds / 60, seconds % 60)
        }
        fun sourceName(row: LibraryWork): String =
            when (row.source) {
                "local" -> prefs.tr("本地导入")
                "tavern-session" -> prefs.tr("酒馆")
                else -> sites[row.source]?.optString("name")?.takeIf(String::isNotBlank) ?: row.source
            }
        fun stackPlayback(time: String, coverWidth: Dp) =
            fontScale > 1.3f || width - coverWidth < 118.dp || time.length > 5
        fun subtitle(row: LibraryWork): String {
            val site = sourceName(row)
            val action = when {
                row.source == "tavern-session" -> "继续对话"
                row.media in setOf("video", "voice") -> "继续播放"
                else -> "继续阅读"
            }
            return "$site · ${prefs.tr(action)}"
        }
        val landscapeWidth = 54.dp
        val landscapeHeight = 36.dp
        val portraitWidth = 36.dp
        val portraitHeight = 50.dp
        val metaLines = if (fontScale > 1.3f) 2 else 1
        val barGap = 5.dp
        val barHeight = 3.dp
        val inset = 8.dp
        fun resumeFraction(row: LibraryWork) =
            if (prefs.incognito || row.contentDomain == "live") 0f else history.fraction(row.source, row.workId)
        // 只给外框预留两行标题。文字按实际行数测量，和封面共用垂直中线。
        val measure = rememberTextMeasurer()
        val height = with(LocalDensity.current) {
            val titlePx = measure.measure("国Mg\n国Mg", style = titleStyle).size.height
            val linePx = measure.measure("国Mg", style = subtitleStyle).size.height
            val footerPx = rows.maxOfOrNull { row ->
                val time = playbackTime(row)
                val coverW = if (isLandscape(row)) landscapeWidth else portraitWidth
                val metaPx = if (time == null) linePx * metaLines
                    else maxOf(linePx, 14.dp.roundToPx()) + if (stackPlayback(time, coverW)) linePx else 0
                metaPx + if (resumeFraction(row) > 0f) barGap.roundToPx() + barHeight.roundToPx() else 0
            } ?: 0
            val textPx = titlePx + 2.dp.roundToPx() + footerPx
            val contentPx = maxOf(textPx, portraitHeight.roundToPx(), landscapeHeight.roundToPx())
            (contentPx + 2 * inset.roundToPx()).toDp().coerceAtLeast(if (phone) 60.dp else 76.dp)
        }
        val cardShape = RoundedCornerShape(ParkRadii.small)
        val thumbShape = RoundedCornerShape(ParkRadii.tiny)
        LazyRow(
            modifier = Modifier.fillMaxWidth().pageGutter(),
            horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
        ) {
            items(rows, key = { it.source + ":" + it.workId }) { row ->
                val p = positions.getValue(row.source to row.workId)
                val landscape = isLandscape(row)
                val coverW = if (landscape) landscapeWidth else portraitWidth
                val coverH = if (landscape) landscapeHeight else portraitHeight
                Surface(
                    modifier = Modifier.width(width),
                    shape = cardShape,
                    color = colors.surfaceContainer,
                ) {
                    val gestures = Modifier.fillMaxWidth().combinedClickable(
                        onLongClickLabel = prefs.tr("更多"),
                        onLongClick = { actions = row },
                        onClick = { open(row, p.pageCount > 0 || p.position != null) },
                    )
                    Row(
                        modifier = gestures.height(height).padding(inset),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = coverW, height = coverH)
                                .clip(thumbShape)
                                .background(colors.surfaceContainerHigh)
                                .border(coverBorderStroke(colors), thumbShape),
                        ) {
                            LibraryCover(
                                store = store,
                                row = row,
                                prefs = prefs,
                                modifier = Modifier.fillMaxSize(),
                                subduedPlaceholder = phone,
                            )
                        }
                        Column(Modifier.weight(1f).padding(start = 6.dp)) {
                            RemoteText(
                                row.title,
                                translated && row.source !in setOf("local", "tavern-session"),
                                prefs,
                                titleStyle,
                                maxLines = 2,
                                cardTitle = true,
                            )
                            Spacer(Modifier.height(2.dp))
                            val time = playbackTime(row)
                            if (time != null) {
                                val progressLabel = prefs.tr("播放进度 {seconds} 秒", mapOf("seconds" to p.position.toString()))
                                val site = sourceName(row)
                                val stacked = stackPlayback(time, coverW)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(painterResource(R.drawable.play_action), null, Modifier.size(14.dp), tint = colors.primary)
                                    Text(time, Modifier.clearAndSetSemantics { contentDescription = progressLabel },
                                        style = subtitleStyle, color = colors.primary, fontWeight = FontWeight.Medium,
                                        maxLines = 1, softWrap = false)
                                    if (!stacked) Text(" · $site", style = subtitleStyle, color = colors.onSurfaceVariant,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (stacked) Text(site, style = subtitleStyle, color = colors.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            } else if (p.pageCount > 0) {
                                val page = row.historyPage.coerceIn(0L, p.pageCount - 1) + 1
                                val progress = if (row.media == "novel") {
                                    "${(page * 100.0 / p.pageCount).toInt()}%"
                                } else prefs.tr("{value0}/{value1} 页", mapOf(
                                    "value0" to page.toString(), "value1" to p.pageCount.toString(),
                                ))
                                val site = sourceName(row)
                                val muted = colors.onSurfaceVariant
                                if (metaLines > 1) {
                                    Text(site, style = subtitleStyle, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(progress, style = subtitleStyle, color = muted, maxLines = 1)
                                } else Row {
                                    Text(site, Modifier.weight(1f, fill = false).alignByBaseline(), style = subtitleStyle, color = muted,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(" · $progress", Modifier.alignByBaseline(), style = subtitleStyle, color = muted, maxLines = 1)
                                }
                            } else {
                                Text(subtitle(row), style = subtitleStyle, color = colors.onSurfaceVariant,
                                    maxLines = metaLines, overflow = TextOverflow.Ellipsis)
                            }
                            val fraction = resumeFraction(row)
                            if (fraction > 0f) {
                                Spacer(Modifier.height(barGap))
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier.fillMaxWidth().height(barHeight).clip(CircleShape),
                                    trackColor = colors.surfaceContainerHighest,
                                    strokeCap = StrokeCap.Butt,
                                    gapSize = 0.dp,
                                    drawStopIndicator = {},
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
