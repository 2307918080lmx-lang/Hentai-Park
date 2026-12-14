package com.hentaipark.hentai_park

import android.icu.text.CompactDecimalFormat
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.park_ffi.HistoryPosition
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.StorageException
import java.util.Locale

internal class WorkCardProgress(
    val positions: Map<Pair<String, String>, HistoryPosition>,
    private val fractions: Map<Pair<String, String>, Float>,
    private val favorites: Set<Pair<String, String>> = emptySet(),
    private val loaded: Set<String> = emptySet(),
) {
    fun position(source: String, id: String) = positions[source to id]
    fun fraction(source: String, row: JSONObject): Float =
        fractions[source to row.optString("id")] ?: 0f
    fun isFavorite(source: String, id: String) = (source to id) in favorites
    fun withFavorites(favorites: Set<Pair<String, String>>) =
        WorkCardProgress(positions, fractions, favorites, loaded)

    // 只保留当前结果内的状态。已查过且没有记录的作品也要记住，翻页时不重复查询。
    fun forRows(store: ProgressStore, source: String, rows: List<JSONObject>, includeHistory: Boolean): WorkCardProgress {
        val ids = rows.mapNotNullTo(mutableSetOf()) { it.optString("id").takeIf(String::isNotBlank) }
        if (ids == loaded) return this
        if (ids.isEmpty()) return Empty
        val nextPositions = positions.filterKeys { it.second in ids }.toMutableMap()
        val nextFractions = fractions.filterKeys { it.second in ids }.toMutableMap()
        val nextFavorites = favorites.filterTo(mutableSetOf()) { it.second in ids }
        val added = ids.filterNot { it in loaded }
        if (added.isNotEmpty()) {
            for (entry in store.workCardStatuses(source, added, includeHistory)) {
                val identity = source to entry.work
                if (entry.favorite) nextFavorites.add(identity)
                entry.progress?.let {
                    nextPositions[identity] = it.history
                    if (it.fraction > 0f) nextFractions[identity] = it.fraction
                }
            }
        }
        return WorkCardProgress(nextPositions, nextFractions, nextFavorites, ids)
    }

    companion object {
        val Empty = WorkCardProgress(emptyMap(), emptyMap())
    }
}

// 主页复用“继续看”已有的历史快照，收藏状态由书库提供。
internal suspend fun loadWorkCardProgress(store: ProgressStore): WorkCardProgress = withContext(Dispatchers.IO) {
    val positions = mutableMapOf<Pair<String, String>, HistoryPosition>()
    val fractions = mutableMapOf<Pair<String, String>, Float>()
    for (entry in store.workCardHistory()) {
        val key = entry.history.source to entry.history.work
        positions[key] = entry.history
        if (entry.fraction > 0f) fractions[key] = entry.fraction
    }
    WorkCardProgress(positions, fractions)
}

@Composable
internal fun rememberWorkCardProgress(
    store: ProgressStore,
    prefs: ReaderPreferences,
    revision: Int,
    source: String,
    rows: List<JSONObject>,
): WorkCardProgress {
    val includeHistory = !prefs.incognito
    return key(store, source, revision, includeHistory) {
        produceState(WorkCardProgress.Empty, rows) {
            val previous = value
            value = try {
                withContext(Dispatchers.IO) { previous.forRows(store, source, rows, includeHistory) }
            } catch (_: StorageException) {
                previous
            }
        }.value
    }
}

@Composable
internal fun WorkCardProgressBar(progress: Float, modifier: Modifier = Modifier) {
    if (progress <= 0f) return
    LinearProgressIndicator(
        progress = { progress },
        modifier = modifier.fillMaxWidth().height(3.dp),
        trackColor = ParkScrims.soft,
        strokeCap = StrokeCap.Butt,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

internal fun workListMetadata(row: JSONObject, kind: String, category: String, prefs: ReaderPreferences): String {
    val parts = linkedSetOf<String>()
    val title = row.optString("title")
    val author = row.filterAuthors().firstOrNull()
    fun add(text: String?) { if (!text.isNullOrBlank() && text != title) parts.add(text) }
    add(author)
    workCardMetadata(row, kind, category, prefs).split(" · ").forEach(::add)
    add(row.opt("category") as? String)
    add(row.opt("duration") as? String)
    val pages = row.optInt("pages")
    if (pages > 0) add(prefs.tr("{value0} 页", mapOf("value0" to pages.toString())))
    return parts.joinToString(" · ")
}

// 最多两项，已在封面角标展示的时长和标记无需重复。
internal fun workCardMetadata(row: JSONObject, kind: String, category: String, prefs: ReaderPreferences): String {
    fun text(key: String) = (row.opt(key) as? String)?.trim().orEmpty()
    fun first(key: String): String {
        val array = row.optJSONArray(key) ?: return text(key)
        return when (val value = array.opt(0)) {
            is String -> value.trim()
            is JSONObject -> sequenceOf("name", "title", "version")
                .mapNotNull { value.opt(it) as? String }.firstOrNull { it.isNotBlank() }.orEmpty()
            else -> ""
        }
    }
    fun count(value: Long): String = if (value < 1000) value.toString() else
        CompactDecimalFormat.getInstance(Locale.forLanguageTag(prefs.copy.locale()), CompactDecimalFormat.CompactStyle.SHORT)
            .format(value)
    val media = text("mediaKind").ifBlank { kind }
    val details = linkedSetOf<String>()
    fun add(value: String) {
        if (value.isNotBlank() && value != text("title") && value != text("badge") && value != text("duration")) {
            details.add(value)
        }
    }
    val language = text("language")
    val label = text("category")
    when {
        media == "voice" || category == "asmr" -> {
            add(when (text("voiceLanguageStatus")) {
                "chineseSpoken" -> prefs.tr("中文配音")
                "chineseSubtitled" -> prefs.tr("中文字幕")
                "foreignOriginal" -> prefs.tr("外语原版")
                else -> language
            })
            add(when (text("voiceMediaForm")) {
                "audioOnly" -> prefs.tr("纯音频")
                "videoOnly" -> prefs.tr("带视频")
                "mixed" -> prefs.tr("音画混合")
                else -> label
            })
        }
        media == "novel" -> {
            add(first("authors").ifBlank { text("author") })
            val chapters = row.optInt("chapterCount")
            if (chapters > 0) add(prefs.tr("章节 · {count}{unread}", mapOf("count" to chapters.toString(), "unread" to "")))
        }
        media == "game" -> {
            add(text("version").ifBlank { first("editions") })
            add(first("platforms").ifBlank { text("platform") })
        }
        media == "video" -> {
            val views = row.optLong("views")
            if (views > 0) add(prefs.tr("{count} 次观看", mapOf("count" to count(views))))
            add(first("editions"))
        }
        else -> {
            add(if (category == "gallery") label else language)
            val pages = row.optInt("pages")
            if (pages > 0) add(prefs.tr("{value0} 页", mapOf("value0" to pages.toString())))
        }
    }
    if (details.size < 2) add(label)
    if (details.size < 2) {
        val rating = row.optDouble("rating")
        val likes = row.optLong("likes")
        if (rating.isFinite() && rating > 0.0) {
            add(prefs.tr("评分 {rating}", mapOf("rating" to "%.1f".format(Locale.ROOT, rating))))
        } else if (likes > 0) {
            add(prefs.tr("点赞数") + " " + count(likes))
        }
    }
    if (details.isEmpty()) add(first("authors").ifBlank { text("uploader") })
    if (details.isEmpty() && category != "doujin") add(text("subtitle"))
    return details.joinToString(" · ")
}
