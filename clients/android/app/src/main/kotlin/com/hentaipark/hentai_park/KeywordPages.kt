package com.hentaipark.hentai_park

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** 每个译词独立保留页号和游标。一次搜索失败只重试该词尚未消费的页。 */
internal class KeywordPages(private val terms: List<String>) {
    private data class Position(val page: Int, val cursor: String?, val more: Boolean, val cursors: Set<String>)
    private val positions = mutableMapOf<String,Position>()

    fun fork(): KeywordPages = KeywordPages(terms).also { it.positions.putAll(positions) }

    fun reset() = positions.clear()

    suspend fun next(load: suspend (String, Int, String?) -> JSONObject): JSONObject {
        val next = positions.toMutableMap()
        val pages = mutableListOf<List<JSONObject>>()
        var failure: Exception? = null
        var total: Long? = null
        for (term in terms) {
            val old = positions[term] ?: Position(0, null, true, emptySet())
            if (!old.more) continue
            try {
                val response = load(term, old.page + 1, old.cursor)
                val cursor = response.optString("cursor").takeUnless { response.isNull("cursor") || it.isBlank() }
                val more = response.optBoolean("hasNext")
                require(!more || cursor == null || cursor !in old.cursors)
                val items = response.getJSONArray("items").objects()
                // 不同译词的命中可能重复，只有单一检索词能直接采用原站总数。
                if (terms.size == 1) total = response.optLong("total", -1L).takeIf { it >= items.size }
                pages += items
                next[term] = Position(old.page + 1, cursor, more, if (cursor == null) old.cursors else old.cursors + cursor)
            } catch (cancel: CancellationException) { throw cancel }
            catch (err: Exception) { failure = err }
        }
        if (pages.isEmpty() && failure != null) throw failure
        currentCoroutineContext().ensureActive()
        positions.putAll(next)
        val rows = JSONArray()
        val seen = mutableSetOf<String>()
        for (i in 0 until (pages.maxOfOrNull { it.size } ?: 0)) for (page in pages) {
            page.getOrNull(i)?.let { if (seen.add(it.getString("id"))) rows.put(it) }
        }
        return JSONObject().put("items", rows).put("total", total).put("hasNext", terms.any { positions[it]?.more != false })
    }
}

/** 单站从聚合检索进入时复用已取得的首页，各自推进同一查询的后续游标。 */
internal data class SearchFirstPage(val terms: List<String>, val document: JSONObject, val paging: KeywordPages)
