package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONArray
import uniffi.park_ffi.GameLinks
import uniffi.park_ffi.ProgressStore

internal fun JSONObject.gameKey(): DownloadKey {
    val item = getJSONObject("item")
    return DownloadKey(item.getString("source"), item.getString("id"), getString("resourceId"), getString("channelId"))
}

internal fun JSONObject.isActiveDownload() = when (optString("status")) {
    "queued", "running" -> true
    else -> false
}

@Composable
internal fun rememberGameQueue(store:ProgressStore,refresh:Int,observeTransfers:Boolean):State<Result<List<JSONObject>>?> {
    val stage by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val started = stage.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    return produceState(null as Result<List<JSONObject>>?,store,refresh,DownloadChanges.revision,observeTransfers,started) {
        if (!started) return@produceState
        var previous: String? = null
        do {
            // JSONObject 按引用比较。相同进度无需重新解析整份队列或触发书库重组。
            val rows = try {
                withContext(Dispatchers.IO) {
                    val raw = store.gameDownloads()
                    if (raw == previous) null else JSONArray(raw).objects().also { previous = raw }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { value = Result.failure(e); break }
            if (rows != null) {
                value = Result.success(rows)
                if (!observeTransfers || rows.none { it.isActiveDownload() }) break
            }
            delay(600)
        } while (true)
    }
}

/** 只在当前进程短时交接用户刚确认的渠道。重试通过站点重新解析。 */
internal object GameQueueGrants {
    private val grants = mutableMapOf<DownloadKey, GameLinks>()
    private val handler = Handler(Looper.getMainLooper())
    fun handoff(key: DownloadKey, links: GameLinks) {
        grants.put(key, links)?.close()
        handler.postDelayed({ if (grants[key] === links) take(key)?.close() }, 120_000)
    }
    fun take(key: DownloadKey) = grants.remove(key)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GameDownloadEntry(row: JSONObject, store: ProgressStore, prefs: ReaderPreferences) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val key = row.gameKey()
    val status = row.getString("status")
    var error by remember(key) { mutableStateOf<String?>(null) }
    var busy by remember(key) { mutableStateOf(false) }
    val saver=rememberDocumentSaver { saved ->
        if(saved!=null) android.widget.Toast.makeText(context,
            prefs.tr(if(saved) "已保存" else "保存失败，请重试"),android.widget.Toast.LENGTH_SHORT).show()
    }
    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { error = null; action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "操作失败，请重试" }
            finally { busy = false }
        }
    }
    fun change(action: String) = perform {
        withContext(Dispatchers.IO) { store.changeGameDownload(key.parts(), action) }
        if (action != "resume") GameQueueGrants.take(key)?.close()
        DownloadChanges.notifyQueued()
    }
    val active = status == "running" || status == "queued"
    val label = when(status) {
        "done" -> "下载完成"
        "running" -> "正在下载"
        "queued" -> "等待下载"
        "failed" -> "下载失败"
        else -> "已取消"
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        RemoteText(row.getJSONObject("item").optString("title"), prefs.autoTranslate, prefs, MaterialTheme.typography.titleSmall)
        SelectionContainer { Column {
            Text(row.getString("filename"))
            val bytes = android.text.format.Formatter.formatShortFileSize(context, row.optLong("bytes"))
            val total = row.optLong("total")
            Text(prefs.tr(label) + " · " + bytes + if (total > 0) " / " + android.text.format.Formatter.formatShortFileSize(context,total) else "")
            if (row.optBoolean("missing")) Text(prefs.tr("本地文件已被删除"))
            if (status == "failed" && !row.optBoolean("missing")) Text(prefs.tr("直链下载失败，可重试或选择网盘渠道"))
            for ((field,name) in listOf("extractionCode" to "提取码","archivePassword" to "解压密码")) {
                if (!row.isNull(field)) row.optString(field).takeIf(String::isNotBlank)?.let { Text(prefs.tr(name) + ": " + it) }
            }
            if (status == "done") Text(row.getString("file"))
        } }
        if (active) {
            val total=row.optLong("total")
            if(total>0) LinearProgressIndicator(progress={ (row.optLong("bytes").toFloat()/total).coerceIn(0f,1f) },modifier=Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (active) OutlinedButton(enabled = !busy, onClick = { change("pause") }) { Text(prefs.tr("取消下载")) }
            else if (status != "done") OutlinedButton(enabled = !busy, onClick = { change("resume") }) { Text(prefs.tr("重新下载")) }
            if (status == "done") {
                OutlinedButton(enabled = !busy, onClick = { perform {
                    val uri = withContext(Dispatchers.IO) { ExportFileProvider.grantGame(context,store,key) }
                    saver(uri,row.getString("filename"),"application/octet-stream")
                } }) { Text(prefs.tr("导出游戏文件")) }
                OutlinedButton(enabled = !busy, onClick = { perform {
                    val uri = withContext(Dispatchers.IO) { ExportFileProvider.grantGame(context,store,key) }
                    val send = Intent(Intent.ACTION_SEND).setType(context.contentResolver.getType(uri)).putExtra(Intent.EXTRA_STREAM,uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send,null))
                } }) { Text(prefs.tr("分享")) }
                OutlinedButton(enabled = !busy, onClick = { perform {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null,row.getString("file")))
                    android.widget.Toast.makeText(context,prefs.tr("已复制"),android.widget.Toast.LENGTH_SHORT).show()
                } }) { Text(prefs.tr("复制文件路径")) }
            }
            if (!active) OutlinedButton(enabled = !busy, onClick = { change("remove") }) { Text(prefs.tr("移除任务（保留文件）")) }
        }
        error?.let { Text(prefs.tr(it),color=MaterialTheme.colorScheme.error) }
    }
}
