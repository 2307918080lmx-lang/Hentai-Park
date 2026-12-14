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
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import uniffi.park_ffi.HistoryPosition
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.ProgressStore

@Composable
internal fun RecentHistoryCards(store:ProgressStore,prefs:ReaderPreferences,rows:List<LibraryWork>,
    positions:Map<Pair<String,String>,HistoryPosition>,sites:Map<String,JSONObject>,translated:Boolean,
    changed:()->Unit,openExisting:(String,String)->Unit,open:(LibraryWork,Boolean)->Unit) {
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
        val height = if (phone) {
            // 每张卡片测量标题和副标题，默认 8 项缓存会在一轮测量中逐出下一轮需要的文本。
            val measure = rememberTextMeasurer(cacheSize = rows.size.coerceIn(1, 20) * 2)
            with(LocalDensity.current) {
                rows.fold(60.dp) { tallest, row ->
                    val coverW = if (isLandscape(row)) landscapeWidth else portraitWidth
                    val coverH = if (isLandscape(row)) landscapeHeight else portraitHeight
                    val textMaxPx = (width - coverW - 22.dp).roundToPx()
                    val bounds = Constraints(maxWidth = textMaxPx)
                    val title = measure.measure(
                        row.title,
                        style = titleStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        constraints = bounds,
                    )
                    val time = playbackTime(row)
                    val stacked = time != null && stackPlayback(time, coverW)
                    val meta = measure.measure(
                        if (stacked) "$time\n${sourceName(row)}" else time ?: subtitle(row),
                        style = subtitleStyle,
                        maxLines = if (stacked) 2 else metaLines,
                        overflow = TextOverflow.Ellipsis,
                        constraints = bounds,
                    )
                    val progress = positions.getValue(row.source to row.workId).pageCount > 0
                    val textHeight = (title.size.height + meta.size.height).toDp() +
                        14.dp + if (progress) 7.dp else 0.dp
                    maxOf(tallest, coverH + 12.dp, textHeight)
                }
            }
        } else {
            76.dp
        }
        val cardShape = RoundedCornerShape(ParkRadii.small)
        val thumbShape = RoundedCornerShape(ParkRadii.tiny)
        LazyRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = ParkGap.page),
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
                        modifier = gestures.heightIn(min = height).padding(horizontal = 8.dp, vertical = 6.dp),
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
                            } else {
                                Text(subtitle(row), style = subtitleStyle, color = colors.onSurfaceVariant,
                                    maxLines = metaLines, overflow = TextOverflow.Ellipsis)
                            }
                            if (p.pageCount > 0) {
                                LinearProgressIndicator(
                                    progress = { ((row.historyPage + 1).toFloat() / p.pageCount).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp)
                                        .height(3.dp)
                                        .clip(CircleShape),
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
