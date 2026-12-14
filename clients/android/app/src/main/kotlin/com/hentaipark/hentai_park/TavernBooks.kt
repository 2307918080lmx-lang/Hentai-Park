package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TavernBooks(store:ProgressStore,prefs:ReaderPreferences,linked:JSONArray,leave:()->Unit,save:suspend (JSONArray,JSONArray)->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val expected=rememberSaveable { linked.toString() }
    var selected by rememberSaveable { mutableStateOf(ArrayList(JSONArray(expected).strings())) }
    var rows by remember { mutableStateOf<List<TavernEntry>?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    var choose by rememberSaveable { mutableStateOf(false) }
    var sites by remember {mutableStateOf<List<JSONObject>?>(null)}
    var siteError by remember {mutableStateOf(false)}
    var siteAttempt by remember {mutableIntStateOf(0)}
    var source by rememberSaveable { mutableStateOf<String?>(null) }
    var work by rememberSaveable { mutableStateOf<String?>(null) }
    var prior by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    LaunchedEffect(revision) {
        try {
            val current=withContext(Dispatchers.IO){store.tavernCatalog().filter {it.kind=="lorebook"}}
            rows=current;error=null
            if(source==null) prior?.let { previous->
                selected=ArrayList((selected+current.map{it.id}.filterNot{it in previous}).distinct())
                prior=null
            }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){rows=null;error="加载失败"}
    }
    LaunchedEffect(choose,siteAttempt) {
        if(choose) {
            sites=null;siteError=false
            try {sites=JSONArray(sourceCall(context,prefs.proxy){s,r->s.discoverySources(r)}).objects().filter {it.optString("type")=="tavern" && it.optBoolean("lorebooks")}}
            catch(e:CancellationException){throw e}
            catch(_:Exception){siteError=true}
        }
    }
    val importFile=rememberLauncherForActivityResult(OpenDocument()){uri->
        if(uri!=null) {
            working=true
            scope.launch {
                try {
                    val id=withContext(Dispatchers.IO){store.importTavernBook(readTavernFile(context,uri))}
                    selected=ArrayList((selected+id).distinct());revision++
                } catch(e:CancellationException){throw e}
                catch(_:Exception){error="导入失败，请检查文件格式"}
                finally{working=false}
            }
        }
    }
    fun back() {
        if(working) return
        when {
            work!=null -> work=null
            source!=null -> {source=null;revision++}
            choose -> choose=false
            preview!=null -> {preview=null;revision++}
            else -> leave()
        }
    }
    Dialog(onDismissRequest=::back,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.systemBarsPadding().fillMaxSize().padding(horizontal=16.dp)) {
                BackHandler(onBack=::back)
                val currentSource=source
                val selectedWork=work?.let(::JSONObject)
                val reading=preview
                TavernBar(prefs, prefs.tr(when {
                    currentSource != null || choose -> "在线浏览"
                    reading != null -> "查看世界书"
                    else -> "关联世界书"
                }), ::back, enabled = !working)
                when {
                    currentSource!=null -> key(currentSource){SiteBrowser(store,prefs,currentSource,selectedWork?.getString("id"),selectedWork,initialFeed="lorebooks"){work=it.toString()}}
                    choose -> {
                        Text(prefs.tr("在线保存世界书后，返回此页确认关联。"))
                        val options=sites
                        when {
                            siteError -> Failure("加载失败",prefs::tr){siteAttempt++}
                            options==null -> CircularProgressIndicator()
                            options.isEmpty() -> Text(prefs.tr("没有可用站点，请先启用或添加。"))
                            else -> LazyColumn {items(options){row->TextButton(onClick={
                                prior=ArrayList(rows.orEmpty().map{it.id});source=row.getString("key");choose=false
                            }){Text(row.optString("name"))}}}
                        }
                    }
                    reading!=null -> {
                        val parts=reading.split(':',limit=2)
                        if(parts.size==2) TavernSourceDetail(store,parts[0],parts[1],null,null,prefs)
                    }
                    else -> {
                        Text(prefs.tr("选择要用于本会话的世界书。角色卡内嵌世界书会自动使用。"),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                            ParkTool(prefs.tr("导入")+" JSON", R.drawable.folder_action, enabled = !working) {
                                importFile.launch(arrayOf("application/json","text/plain"))
                            }
                            ParkTool(prefs.tr("在线浏览"), R.drawable.nav_discovery, enabled = !working && rows != null) { choose = true }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        error?.let {Failure(it,prefs::tr){revision++}}
                        LazyColumn(Modifier.weight(1f)){
                            items(rows.orEmpty(),key={it.id}){row->ListItem(headlineContent={Text(row.title)},leadingContent={
                                Checkbox(row.id in selected,{on->selected=ArrayList(if(on) (selected+row.id).distinct() else selected-row.id)},enabled=!working)
                            },trailingContent={TextButton(enabled=!working,onClick={preview=row.id}){Text(prefs.tr("查看世界书"))}})}
                        }
                        Button(enabled=!working && rows!=null,onClick={
                            working=true
                            scope.launch {
                                try {val available=rows.orEmpty().mapTo(hashSetOf()){it.id};save(JSONArray(expected),JSONArray(selected.filter {it in available}))}
                                catch(e:CancellationException){throw e}
                                catch(_:Exception){error="保存失败，请重试"}
                                finally{working=false}
                            }
                        }){Text(prefs.tr("保存"))}
                    }
                }
            }
        }
    }
}
