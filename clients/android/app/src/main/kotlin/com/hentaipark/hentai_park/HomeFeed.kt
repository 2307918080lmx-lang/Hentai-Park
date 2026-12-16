package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SourceFailure
import org.json.JSONArray
import org.json.JSONObject

internal class HomeFeed(val arguments: String, val proxy: String, private val store: ProgressStore?) {
    private var snapshot: HomeSnapshots.Ticket? = null
    var restoring by mutableStateOf(store != null)
        private set
    val needsRefresh get() = page == 1 || previewing
    private var previewing = false

    private fun discardPreview() {
        if (!previewing) return
        items.clear()
        firstBatchSize = 0
        previewing = false
    }
    val items = mutableStateListOf<JSONObject>()
    var firstBatchSize by mutableIntStateOf(0)
        private set
    private val seen = mutableSetOf<String>()
    private val cursors = mutableSetOf<String>()
    private var page = 1
    private var offset = 0
    private var cursor: String? = null
    private var restartRequired = false
    var more by mutableStateOf(true)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var automaticPaused by mutableStateOf(false)
        private set

    suspend fun load(
        context: Context, source: String, retry: Boolean, reader: ManualSiteReader,
        replacingPreview: () -> Unit,
    ) {
        if (loading || (!retry && (error != null || automaticPaused || !more))) return
        if (retry && (restartRequired || !more)) {
            page = 1
            offset = 0
            cursor = null
            seen.clear()
            cursors.clear()
            items.clear()
            firstBatchSize = 0
            more = true
            restartRequired = false
        }
        loading = true
        error = null
        automaticPaused = false
        try {
            if (page == 1 && store != null) {
                val ticket = HomeSnapshots.ticket(context, store, source, proxy, arguments)
                if (previewing && snapshot?.identity != ticket?.identity) discardPreview()
                snapshot = ticket
                if (!previewing && ticket != null) {
                    val cached = HomeSnapshots.read(context, ticket)
                    if (cached.isNotEmpty()) {
                        // 快照只参与展示，不能影响新一轮分页、过滤和去重。
                        items.addAll(cached)
                        firstBatchSize = cached.size
                        previewing = true
                    }
                }
                restoring = false
            }
            repeat(3) {
                val args = JSONArray(arguments)
                args.getJSONObject(1).put("page", page).put("offset", offset).put("cursor", cursor)
                val body = reader.homePage(context, proxy, source, args.toString(), interactive = retry)
                // 页面不可见时允许取消解析结果，去重和游标只在回到主线程后一起推进。
                val (result, raw) = withContext(Dispatchers.Default) {
                    val doc = JSONObject(body)
                    val rows = buildList {
                        for (section in doc.optJSONArray("sections").objects()) {
                            addAll(section.optJSONArray("items").objects())
                        }
                        addAll(doc.optJSONArray("items").objects())
                    }
                    doc to rows
                }
                val fresh = raw.filter { it.optString("id").let { id -> id.isNotBlank() && seen.add(id) } }
                val firstBatch = firstBatchSize == 0 || previewing
                if (previewing && (fresh.isNotEmpty() || !result.optBoolean("hasNext"))) {
                    replacingPreview()
                    discardPreview()
                }
                items.addAll(fresh)
                if (firstBatchSize == 0) firstBatchSize = fresh.size
                more = result.optBoolean("hasNext")
                cursor = result.optString("cursor").takeUnless { result.isNull("cursor") }
                val next = cursor
                if (more && next != null && !cursors.add(next)) {
                    restartRequired = true
                    error = "分页链接无效"
                    return
                }
                offset += raw.size
                page++
                if (firstBatch && (!more || fresh.isNotEmpty())) {
                    snapshot?.let { HomeSnapshots.save(context, it, fresh) }
                }
                if (!more || fresh.isNotEmpty()) return
            }
            automaticPaused = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: ManualReadDismissed) {
            error = "需要确认访问"
        } catch (e: Exception) {
            RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceFeed, e)
            if (e is SourceFailure.LoginRequired || e is SourceFailure.AccessDenied ||
                e is SourceFailure.Configuration || e is SourceFailure.Unsupported) {
                items.clear()
                firstBatchSize = 0
                previewing = false
                restartRequired = true
                snapshot?.let { HomeSnapshots.save(context, it, emptyList()) }
                snapshot = null
            }
            error = sourceMessage(e)
        } finally {
            loading = false
        }
    }
}
