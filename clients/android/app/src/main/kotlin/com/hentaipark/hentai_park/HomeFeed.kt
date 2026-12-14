package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod

internal class HomeFeed(val arguments: String, val proxy: String) {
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

    suspend fun load(context: Context, source: String, retry: Boolean = false, reader: ManualSiteReader? = null) {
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
            repeat(3) {
                val args = JSONArray(arguments)
                args.getJSONObject(1).put("page", page).put("offset", offset).put("cursor", cursor)
                val body = if (reader != null) {
                    reader.read(context, proxy) { service, request ->
                        service.browse(source, BrowseMethod.FEED, args.toString(), request)
                    }
                } else sourceCall(context, proxy) { service, request ->
                    val response = service.browse(source, BrowseMethod.FEED, args.toString(), request)
                    response.confirmation?.use { throw uniffi.park_ffi.SourceFailure.ConfirmationRequired() }
                    requireNotNull(response.content)
                }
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
                if (!more || fresh.isNotEmpty()) return
            }
            automaticPaused = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: ManualReadDismissed) {
            error = "需要确认访问"
        } catch (e: Exception) {
            error = sourceMessage(e)
        } finally {
            loading = false
        }
    }
}
