package com.hentaipark.hentai_park

import android.content.Context

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.BrowseMethod

internal data class SubscriptionRead(val key: String, val source: String, val work: String, val chapter: String?, val post: Boolean,
                                     val detail: JSONObject? = null)
internal val LocalSubscriptionRead = compositionLocalOf<SubscriptionRead?> { null }

internal fun JSONObject.postDetail(scope: JSONObject): JSONObject {
    val post=JSONObject(toString())
    val blocks=JSONArray()
    val text=post.optString("text")
    if(text.isNotBlank()) blocks.put(JSONObject().put("type","text").put("text",text))
    for ((index,media) in post.optJSONArray("media").objects().withIndex()) {
        val block=JSONObject(media.toString())
        if(!block.has("id")) block.put("id","media:$index")
        blocks.put(block)
    }
    if(post.optString("title").isBlank()) post.put("title",text.trim().lineSequence().firstOrNull()?.take(120).orEmpty().ifBlank { post.getString("id") })
    return post.put("blocks",blocks).put("downloadScope",scope)
}

internal suspend fun readSubscriptionPost(reader: ManualSiteReader, context: Context, proxy: String, source: String,
                                          target: String, id: String): JSONObject? {
    val visited = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val args = JSONArray().put(target).put(JSONObject().put("cursor", cursor ?: JSONObject.NULL))
        val batch = JSONObject(reader.read(context,proxy) { service, request ->
            service.browse(source, BrowseMethod.SUBSCRIPTION_POSTS, args.toString(), request)
        })
        val post = batch.getJSONArray("items").objects().find { it.optString("id") == id }
        if (post != null) return post.postDetail(JSONObject().put("target",target))
        if (!batch.getBoolean("hasNext")) return null
        cursor = batch.opt("cursor") as? String
        require(!cursor.isNullOrBlank() && visited.add(cursor))
    } while (true)
}

@Composable
internal fun SubscriptionEvents(store: ProgressStore, prefs: ReaderPreferences, revision: Int,
                                open: (SubscriptionRead) -> Unit) {
    val rows = remember(store, revision) { mutableStateListOf<JSONObject>() }
    var page by remember(store, revision) { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var more by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var loadFailed by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var editFailed by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var deletion by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val reader = rememberSiteReader(prefs)
    var failedTarget by remember { mutableStateOf<SubscriptionRead?>(null) }
    fun openTarget(target: SubscriptionRead) {
        if (editing) return
        if (target.post) { open(target); return }
        editing = true
        failedTarget = null
        scope.launch {
            try {
                val args = JSONArray().put(target.work)
                val saved = withContext(Dispatchers.IO) { store.storedWork(target.source, target.work) }
                if (saved != null) args.put(JSONObject(saved))
                val detail = JSONObject(reader.read(context, prefs.proxy) { service, request ->
                    service.browse(target.source, BrowseMethod.DETAIL, args.toString(), request)
                })
                require(detail.optString("id",target.work)==target.work && detail.optString("title").isNotBlank())
                open(target.copy(detail = detail))
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failedTarget = target }
            finally { editing = false }
        }
    }

    LaunchedEffect(store, revision, refresh, page, retry) {
        loading = true
        loadFailed = false
        try {
            val cursor = if (page > 0) rows.lastOrNull() else null
            val next = withContext(Dispatchers.IO) {
                JSONArray(store.subscriptionEventPage(cursor?.getLong("createdAt"), cursor?.getString("key").orEmpty(), 100u)).objects()
            }
            if (page == 0) rows.clear()
            rows.addAll(next)
            more = next.size == 100
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { loadFailed = true }
        finally { loading = false }
    }
    fun change(action: () -> Unit) {
        if (editing) return
        editing = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                editFailed = false
                page = 0
                refresh++
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { editFailed = true }
            finally { editing = false }
        }
    }
    Box(Modifier.padding(horizontal=16.dp)) {
        ParkTool(prefs.tr("管理"), R.drawable.more_action, enabled = rows.isNotEmpty() && !editing && !loading) { menu=true }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(text = { Text(prefs.tr("全部标为已读")) }, onClick = {
                menu = false
                change { store.readAllSubscriptionEvents() }
            })
            DropdownMenuItem(text = { Text(prefs.tr("清空订阅更新")) }, onClick = { menu = false; deletion = "" })
        }
    }
    HorizontalDivider(Modifier.padding(horizontal=16.dp), color=MaterialTheme.colorScheme.outlineVariant)
    if (editFailed) Text(prefs.tr("操作失败，请重试"), Modifier.padding(16.dp))
    failedTarget?.let { target ->
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(prefs.tr("操作失败，请重试"), Modifier.weight(1f).padding(12.dp))
            TextButton(onClick = { openTarget(target) }, enabled = !editing) { Text(prefs.tr("重试")) }
        }
    }
    LazyColumn {
        items(rows, key = { it.getString("key") }) { event ->
            ListItem(headlineContent = { Text(event.getString("title")) },
                supportingContent = { Text(prefs.tr(if (event.getBoolean("unread")) "未读" else "已读")) },
                trailingContent = { IconButton(onClick = { deletion = event.getString("key") }, enabled = !editing) {
                    Icon(painterResource(R.drawable.delete_action), prefs.tr("删除订阅更新"))
                } },
                modifier = Modifier.clickable(enabled = !editing) {
                    val route = event.getJSONObject("route")
                    val post = route.optString("kind") == "post"
                    val work = if (post) route.getString("id") else route.optString("workId").ifBlank { route.getString("id") }
                    openTarget(SubscriptionRead(event.getString("key"), event.getString("source"), work, route.optString("chapterId").ifBlank { null }, post))
                })
        }
        item {
            when {
                loading -> CircularProgressIndicator(Modifier.padding(16.dp))
                loadFailed -> TextButton(onClick = { retry++ }) { Text(prefs.tr("重试")) }
                more -> TextButton(onClick = { page++ }, enabled = !editing) { Text(prefs.tr("加载更多")) }
                rows.isEmpty() -> Text(prefs.tr("暂无订阅更新"), Modifier.padding(16.dp))
            }
        }
    }
    deletion?.let { key ->
        AlertDialog(onDismissRequest = { deletion = null }, title = { Text(prefs.tr(if (key.isEmpty()) "清空订阅更新" else "删除订阅更新")) },
            text = { Text(prefs.tr("仅删除更新记录，保留订阅和已检查状态，不会重复推送已发现的内容。")) },
            confirmButton = { TextButton(onClick = {
                deletion = null
                change { store.removeSubscriptionEvents(key.ifEmpty { null }) }
            }) { Text(prefs.tr(if (key.isEmpty()) "清空" else "删除")) } },
            dismissButton = { TextButton(onClick = { deletion = null }) { Text(prefs.tr("取消")) } })
    }
}
