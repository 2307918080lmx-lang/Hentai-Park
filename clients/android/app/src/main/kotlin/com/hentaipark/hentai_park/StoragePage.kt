package com.hentaipark.hentai_park

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.StorageUsage

@Composable
internal fun StoragePage(store: ProgressStore, prefs: ReaderPreferences, changed: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cache = context.cacheDir.absolutePath
    val covers = LocalDecodedCovers.current
    var usage by remember { mutableStateOf<StorageUsage?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf<List<JSONObject>?>(null) }
    var selected by remember { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(revision) {
        try {
            usage = withContext(Dispatchers.IO) { store.storageUsage(cache, backupDirectory(context).absolutePath) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }
    fun operate(action: suspend () -> String) {
        if (busy) return
        busy = true; error = false; status = ""
        scope.launch {
            try { status = action(); revision++ }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    fun clear(home: Boolean) = operate {
        try {
            withContext(Dispatchers.IO) { store.clearStorageCache(cache,home) }
        } finally {
            if (!home) covers?.clear()
        }
        changed()
        prefs.tr("缓存已清除")
    }
    fun bytes(value: ULong?) = value?.let { Formatter.formatShortFileSize(context, it.toLong()) } ?: prefs.tr("计算中…")
    BackHandler { if (!busy) back() }
    SettingsLayout(prefs, prefs.tr("存储空间"), back, backEnabled = !busy) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
            if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (error) item { Failure("加载失败",prefs::tr) { error=false; revision++ } }
            if (status.isNotEmpty()) item { Text(status, Modifier.padding(horizontal = 16.dp)) }
            for ((label, home) in listOf("主页数据缓存" to true,"媒体缓存" to false)) item {
                ListItem(headlineContent={ Text(prefs.tr(label)) }, supportingContent={
                    Text(bytes(if (home) usage?.homeCache else usage?.mediaCache))
                }, trailingContent={
                    TextButton(enabled=!busy && usage!=null,onClick={ clear(home) }) { Text(prefs.tr("清除")) }
                })
            }
            item { ListItem(headlineContent={Text(prefs.tr("书库数据库"))},supportingContent={Text(bytes(usage?.database))}) }
            item { ListItem(headlineContent={Text(prefs.tr("备份文件"))},supportingContent={Text(bytes(usage?.backups))}) }
            item { ListItem(headlineContent={Text(prefs.tr("全部下载"))},supportingContent={Text(bytes(usage?.downloads?.values?.sum()))}) }
            for ((source,size) in usage?.downloads.orEmpty().toSortedMap()) item {
                ListItem(headlineContent={Text(if(source=="local") prefs.tr("本地导入") else source)},supportingContent={Text(bytes(size))})
            }
            if ((usage?.unavailable ?: 0u)>0u) item {
                Text(prefs.tr("离线文件不可用，请检查存储位置后重试"), Modifier.padding(horizontal = 16.dp))
            }
            item {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    ParkTool(prefs.tr("删除已读章节的下载"), R.drawable.delete_action, !busy) { deleting = true }
                    Text(prefs.tr("只删除标记为已读的漫画章节，本地导入不受影响"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                StoragePathRow(prefs,"下载位置",downloadDirectory(context,prefs.downloadDirectory))
                TextButton(modifier = Modifier.padding(horizontal = 8.dp), enabled=!busy,onClick={ operate {
                    sources=JSONObject(sourceCall(context,prefs.proxy){s,r->s.pluginRegistry(r)}).getJSONArray("sources").objects()
                    ""
                } }) { Text(prefs.tr("清除某个站点的 Cookie")) }
            }
        }
    }
    if (deleting) AlertDialog(onDismissRequest={deleting=false},title={Text(prefs.tr("删除已读章节的下载"))},
        text={Text(prefs.tr("只删除标记为已读的漫画章节，本地导入不受影响"))},
        confirmButton={TextButton(onClick={deleting=false;operate {
            val count=withContext(Dispatchers.IO){store.deleteReadDownloads()};changed()
            prefs.tr("已删除 {value0} 个章节",mapOf("value0" to count.toString()))
        }}) {Text(prefs.tr("删除"))}},dismissButton={TextButton(onClick={deleting=false}){Text(prefs.tr("取消"))}})
    sources?.let { sites ->
        AlertDialog(onDismissRequest={sources=null},title={Text(prefs.tr("清除哪个站点的 Cookie？"))},
            text={LazyColumn {items(sites,key={it.getString("key")}){site->
                TextButton(onClick={selected=site;sources=null}){Text(site.optString("name").ifBlank{site.getString("key")})}
            }}},confirmButton={},dismissButton={TextButton(onClick={sources=null}){Text(prefs.tr("取消"))}})
    }
    selected?.let { site ->
        val key=site.getString("key")
        val name=site.optString("name").ifBlank{key}
        AlertDialog(onDismissRequest={selected=null}, title={Text(name)},text={Text(prefs.tr("会退出该站点基于 Cookie 的登录，Cloudflare 验证也需要重新通过"))},
            confirmButton={TextButton(onClick={selected=null;operate {
                sourceCall(context,prefs.proxy){s,r->s.clearSiteCookies(key,AndroidRecoveryBrowser,r)}
                AndroidSources.clearSource(key)
                prefs.tr("已清除 {value0} 的 Cookie",mapOf("value0" to name))
            }}){Text(prefs.tr("清除"))}},dismissButton={TextButton(onClick={selected=null}){Text(prefs.tr("取消"))}})
    }
}
