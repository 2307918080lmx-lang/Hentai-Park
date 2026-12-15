package com.hentaipark.hentai_park

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*
import java.io.ByteArrayOutputStream

private fun JSONArray.rows() = List(length()) { getJSONObject(it) }

internal suspend fun <T> nativeRequest(run:(Request)->T):T = coroutineScope {
    val request=Request()
    val watcher=launch(start=CoroutineStart.UNDISPATCHED) {try {awaitCancellation()} finally {request.cancel()} }
    try {withContext(Dispatchers.IO){run(request)}}
    finally {withContext(NonCancellable){watcher.cancelAndJoin();request.close()}}
}

internal suspend fun <T> sourceCall(context:Context,proxy:String,run:(SourceService,Request)->T):T =
    nativeRequest { request ->
        val service = try { AndroidSources.get(context,proxy) }
        catch (e: Exception) { RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceHost,e); throw e }
        run(service, request)
    }

internal fun SourceService.applyPluginChange(context: Context, offer: PluginOffer, request: Request) {
    val info = JSONObject(offer.description())
    val source = info.optJSONObject("manifest")?.optString("key").orEmpty()
        .ifBlank { info.optJSONObject("existing")?.optString("key").orEmpty() }
    confirmPlugin(offer, AndroidRecoveryBrowser, request)
    if (source.isNotBlank()) HomeSnapshots.invalidate(context, source)
}

internal suspend fun checkInstalledPlugins(context: Context, prefs: ReaderPreferences): Pair<List<PluginChange>, String?> =
    sourceCall(context, prefs.proxy) { service, request ->
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        service.checkAllPluginUpdates(version, request).use { result ->
            val changes = result.items()
            val notice = when {
                result.incomplete() -> "部分站点更新失败"
                changes.isEmpty() -> "站点已是最新版本"
                else -> null
            }
            changes to notice
        }
    }

@Composable
internal fun PluginManager(prefs:ReaderPreferences,initial:List<PluginChange>,checkSoftware:()->Unit,addAtStart:Boolean=false,leave:()->Unit) {
    val context=LocalContext.current
    val version=remember { context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty() }
    val scope=rememberCoroutineScope()
    var revision by remember {mutableIntStateOf(0)}
    var busy by remember {mutableStateOf(false)}
    var message by remember {mutableStateOf<String?>(null)}
    var rows by remember {mutableStateOf(emptyList<JSONObject>())}
    var changes by remember(initial) {mutableStateOf(initial)}
    val listState=rememberLazyListState()
    LaunchedEffect(changes){if(changes.isNotEmpty())listState.scrollToItem(0)}
    var offer by remember {mutableStateOf<PluginOffer?>(null)}
    var address by rememberSaveable {mutableStateOf<String?>(if(addAtStart) "" else null)}
    var repository by remember {mutableStateOf<List<JSONObject>?>(null)}
    var selected by rememberSaveable {mutableStateOf<String?>(null)}
    var sorting by rememberSaveable {mutableStateOf(false)}
    var managing by rememberSaveable {mutableStateOf(false)}
    var updating by remember {mutableStateOf(false)}
    DisposableEffect(offer) {val saved=offer;onDispose {saved?.close()}}
    val currentChanges by rememberUpdatedState(changes)
    DisposableEffect(changes) {
        val saved=changes
        onDispose {saved.filterNot { it in currentChanges }.forEach { it.close() }}
    }
    DisposableEffect(Unit) { onDispose { currentChanges.forEach { it.close() } } }
    fun work(action:suspend ()->Unit) {
        if (busy) return
        busy=true
        message=null
        scope.launch {
            try {action()}
            catch (e:CancellationException) {throw e}
            catch (_:Exception) {message="站点加载失败，请重试"}
            finally {busy=false}
        }
    }
    LaunchedEffect(revision) {
        try {
            rows=JSONObject(sourceCall(context,prefs.proxy){s,r->s.pluginRegistry(r)})
                .getJSONArray("sources").rows().sortedBy { it.optInt("order") }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){message="站点加载失败，请重试"}
    }
    val file=rememberLauncherForActivityResult(OpenDocument()){uri->
        if(uri!=null) work {
            offer=sourceCall(context,prefs.proxy){s,r->
                val bytes=requireNotNull(context.contentResolver.openInputStream(uri)).use { input->
                    val out=ByteArrayOutputStream()
                    val buffer=ByteArray(16*1024)
                    while(true) {
                        val count=input.read(buffer)
                        if(count<0) break
                        require(out.size()+count<=4*1024*1024)
                        out.write(buffer,0,count)
                    }
                    out.toByteArray()
                }
                s.previewPluginFile(bytes,version,r)
            }
        }
    }
    if(managing) {
        BatchSites(prefs,rows) { managing=false; changes=emptyList(); revision++ }
        return
    }
    if(sorting) { SiteOrderPage(prefs, { sorting=false; address="" }, { found -> changes=found; sorting=false }) { sorting=false; revision++ }; return }
    selected?.let { key ->
        val row = rows.firstOrNull { it.getString("key") == key }
        if (row != null) {
            key(key) { SourceOptions(key,prefs,disabled=!row.optBoolean("enabled",true)) { selected=null; revision++ } }
        } else {
            BackHandler { selected=null }
            if (message == null) CircularProgressIndicator()
            else Failure(message.orEmpty(),prefs::tr) { selected=null; revision++ }
        }
        return
    }
    BackHandler(onBack=leave)
    SettingsLayout(prefs, prefs.tr("站点管理"), leave, actions = {
        ParkTool(prefs.tr("软件更新"), enabled = !busy, onClick = checkSoftware)
    }) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ParkTool(prefs.tr("添加站点"), R.drawable.add_action, !busy) { address = "" }
            ParkTool(prefs.tr("文件"), R.drawable.folder_action, !busy) { file.launch(arrayOf("*/*")) }
            ParkTool(prefs.tr("检查更新"), R.drawable.refresh_action, !busy) {
                work {
                    val (found, notice) = checkInstalledPlugins(context, prefs)
                    changes = found
                    message = notice
                }
            }
            ParkTool(prefs.tr("批量操作"), R.drawable.select_action, !busy && rows.isNotEmpty()) { managing = true }
            ParkTool(prefs.tr("排序"), R.drawable.swap_vertical, !busy) { sorting = true }
        }
        if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(prefs.tr(it), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium) }
        val updates = remember(changes) { changes.filter { !JSONObject(it.description()).isNull("entry") } }
        if (updates.isNotEmpty()) {
            Button(modifier = Modifier.padding(horizontal = 16.dp), enabled=!busy, onClick={ updating=true }) {
                Text(prefs.tr("更新全部") + " (${updates.size})")
            }
        }
        if (updating) {
            AlertDialog(onDismissRequest={updating=false},title={Text(prefs.tr("更新全部"))},text={
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(prefs.tr("确认前请核对插件来源和版本。"))
                    for (change in updates) {
                        val entry=JSONObject(change.description()).getJSONObject("entry")
                        Text(listOf(entry.optString("name",entry.getString("key")),entry.getString("version"),
                            android.net.Uri.parse(entry.getString("url")).host).joinToString(" · "))
                    }
                }
            },dismissButton={TextButton(onClick={updating=false}){ Text(prefs.tr("取消")) }},
                confirmButton={TextButton(onClick={
                    updating=false
                    work {
                        val applied = mutableSetOf<PluginChange>()
                        for (change in updates) {
                            try {
                                sourceCall(context,prefs.proxy) { service,request ->
                                    service.previewPluginChange(change,version,request).use { candidate ->
                                        service.applyPluginChange(context, candidate, request)
                                    }
                                }
                                applied.add(change)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { message="部分站点更新失败" }
                        }
                        prefs.displayOrder.clear()
                        changes=changes.filterNot { it in applied }
                        revision++
                    }
                }){Text(prefs.tr("更新全部"))}})
        }
        LazyColumn(state=listState) {
            items(changes){change->
                val info=remember(change){JSONObject(change.description())}
                val old=info.getJSONObject("existing")
                val next=info.optJSONObject("entry")
                ListItem(headlineContent={Text(next?.optString("name") ?: old.getString("key"))},
                    supportingContent={
                        Text(listOfNotNull(old.optString("version"),next?.optString("version")).joinToString(" → ") +
                            if(old.optString("origin")=="url") " · "+prefs.tr("第三方站点") else "")
                    },
                    trailingContent={TextButton(enabled=!busy,onClick={work {
                        offer=sourceCall(context,prefs.proxy){s,r->s.previewPluginChange(change,version,r)}
                    }}){Text(prefs.tr(if(next==null)"移除" else "预览"))}})
            }
            items(rows,key={it.getString("key")}) {row->
                ListItem(modifier=Modifier.clickable(enabled=!busy){selected=row.getString("key")},headlineContent={Text(row.getString("key"))},supportingContent={
                    Text(listOfNotNull(row.optString("version"),prefs.tr(when(row.optString("origin","builtin")){
                        "builtin"->"内置站点";"official"->"官方站点仓库";else->"第三方站点"
                    }),prefs.tr("已停用").takeIf{!row.optBoolean("enabled",true)}).joinToString(" · "))
                },trailingContent={Switch(checked=row.optBoolean("enabled",true),enabled=!busy,onCheckedChange={enabled->work {
                    sourceCall(context, prefs.proxy) { s, r ->
                        val source = row.getString("key")
                        s.setPluginEnabled(source, enabled, r)
                        HomeSnapshots.invalidate(context, source)
                    }
                    prefs.displayOrder.clear()
                    revision++
                }})})
            }
        }
    }
    address?.let {url->
        var pasteFailed by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest={address=null},title={Text(prefs.tr("添加站点"))},text={
            Column {
                OutlinedTextField(value=url,onValueChange={address=it;pasteFailed=false},singleLine=true,label={Text("HTTPS URL")},
                    trailingIcon = {
                        TextButton(onClick = {
                            try {
                                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                                val clip = clipboard?.primaryClip
                                if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.let { address = it.toString().trim() }
                                pasteFailed = false
                            } catch (_: SecurityException) { pasteFailed = true }
                        }) { Text(prefs.tr("粘贴")) }
                    })
                if (pasteFailed) Text(prefs.tr("无法读取剪贴板，请重试"), color=MaterialTheme.colorScheme.error)
            }
        },dismissButton={TextButton(onClick={address=null}){Text(prefs.tr("取消"))}},confirmButton={
            TextButton(enabled=url.isNotBlank(),onClick={address=null;work {
                val target=url.trim()
                if(android.net.Uri.parse(target).lastPathSegment?.endsWith(".json",true)==true) {
                    repository=JSONArray(sourceCall(context,prefs.proxy){s,r->s.pluginRepository(target,r)}).rows()
                } else offer=sourceCall(context,prefs.proxy){s,r->s.previewPluginUrl(target,null,version,r)}
            }}){Text(prefs.tr("预览"))}
        })
    }
    repository?.let{entries->
        val linked = entries.filterNot { it.isNull("linkVersion") }.map { it.getString("key") }
        AlertDialog(onDismissRequest={repository=null},title={Text(prefs.tr("添加站点"))},text={
            LazyColumn{
                if (linked.isNotEmpty()) item {
                    Text(linked.joinToString(" · "))
                    Button(onClick={
                        repository=null
                        work {
                            sourceCall(context, prefs.proxy) { service, request ->
                                service.linkPluginRepository(entries.first().getString("repositoryUrl"), linked, request)
                            }
                            revision++
                            val (found,notice) = checkInstalledPlugins(context,prefs)
                            changes = found
                            message = notice
                        }
                    }) { Text(prefs.tr("关联已安装站点并检查更新")) }
                }
                items(entries){entry->
                TextButton(onClick={repository=null;work {
                    offer=sourceCall(context,prefs.proxy){s,r->s.previewRepositoryPlugin(entry.getString("url"),
                        if(entry.isNull("sha256")) null else entry.getString("sha256"),entry.getString("repositoryUrl"),
                        if(entry.isNull("key")) null else entry.getString("key"),version,r)}
                }}){Text(entry.getString("name"))}
            }}
        },confirmButton={TextButton(onClick={repository=null}){Text(prefs.tr("取消"))}})
    }
    offer?.let {candidate->
        PluginReview(prefs,candidate,busy,message,{offer=null}) {
            work {
                sourceCall(context,prefs.proxy){s,r->s.applyPluginChange(context, candidate, r)}
                prefs.displayOrder.clear()
                offer=null;changes=emptyList();revision++
            }
        }
    }
}

@Composable
internal fun PluginReview(prefs: ReaderPreferences, candidate: PluginOffer, busy: Boolean,
                          message: String?, cancel: () -> Unit, confirm: () -> Unit) {
        val info=remember(candidate){JSONObject(candidate.description())}
        val manifest=info.optJSONObject("manifest")
        val old=info.optJSONObject("existing")
        val withdraw=info.optBoolean("withdrawn")
        val action=when { info.optBoolean("personal")->"卸载";withdraw->"移除";info.optString("origin")=="builtin"->"恢复内置版本";else->"安装" }
        AlertDialog(onDismissRequest={if(!busy)cancel()},title={Text(manifest?.optString("name") ?: old?.optString("key").orEmpty())},
            text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                val key = manifest?.optString("key").orEmpty().ifBlank { old?.optString("key").orEmpty() }
                if (key.isNotEmpty()) ReviewField(key)
                ReviewField(listOfNotNull(old?.optString("version"),manifest?.optString("version")).joinToString(" → "))
                if(withdraw) Text(prefs.tr("这个站点的设置、登录信息与 Cookie 都会被删除。书架中的收藏与下载不受影响。"))
                else {
                    ReviewField(info.optString("url").ifBlank {prefs.tr("文件")})
                    ReviewField("SHA-256 "+info.optString("sha256"))
                    val domains=manifest?.optJSONArray("domains")?:JSONArray()
                    if(domains.length()>0) ReviewField(prefs.tr("所属站点")+"\n"+List(domains.length()){domains.getString(it)}.joinToString(", "))
                    Text(prefs.tr("站点脚本会以你的身份访问上述站点。只安装你信任的来源。"))
                }
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                message?.let{Text(prefs.tr(it))}
            }},dismissButton={TextButton(enabled=!busy,onClick=cancel){Text(prefs.tr("取消"))}},
            confirmButton={Button(enabled=!busy,onClick=confirm){Text(prefs.tr(action))}})
}


@Composable
private fun ReviewField(value: String) {
    androidx.compose.foundation.text.selection.SelectionContainer { Text(value) }
}

@Composable
internal fun PluginMaintenance(source:String,prefs:ReaderPreferences,leave:()->Unit,updated:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var record by remember(source){mutableStateOf<JSONObject?>(null)}
    var file by remember(source){mutableStateOf<String?>(null)}
    var attempt by remember(source){mutableIntStateOf(0)}
    var active by remember(source){mutableStateOf(false)}
    var error by remember(source){mutableStateOf<String?>(null)}
    var offer by remember(source){mutableStateOf<PluginOffer?>(null)}
    DisposableEffect(offer){val previous=offer;onDispose{previous?.close()}}
    LaunchedEffect(source,attempt) {
        error=null
        try {
            record=JSONObject(sourceCall(context,prefs.proxy){s,r->s.pluginRegistry(r)}).getJSONArray("sources").objects().find {it.optString("key")==source}
            file=withContext(Dispatchers.IO){
                val text=context.assets.open("sources/index.json").bufferedReader().use {it.readText()}
                JSONObject(text).getJSONArray("sources").objects().find {it.getString("key")==source}?.getString("file")
            }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){error="站点加载失败，请重试"}
    }
    val row=record
    val managed=row?.optString("origin","builtin") in setOf("builtin","official")
    fun select(action:String) {
        if(active || row==null) return
        active=true;error=null
        scope.launch {
            try {
                val version=context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty()
                val bytes=if(action=="restore") withContext(Dispatchers.IO){
                    val name=requireNotNull(file)
                    require(name==name.substringAfterLast('/') && name==name.substringAfterLast('\\') && name.endsWith(".js"))
                    context.assets.open("sources/"+name).use {it.readBytes()}
                } else null
                offer=sourceCall(context,prefs.proxy){s,r->s.previewInstalledPlugin(row.toString(),action,bytes,version,r)}
            } catch(e:CancellationException){throw e}
            catch(_:Exception){error="站点加载失败，请重试"}
            finally{active=false}
        }
    }
    if(row!=null) {
        if(managed && file!=null) ParkTool(prefs.tr("恢复内置版本"), R.drawable.restore_order, !active) { select("restore") }
        if(!managed) {
            if(row.optString("url").isNotBlank()) ParkTool(prefs.tr("从原地址更新"), R.drawable.refresh_action, !active) { select("update") }
            TextButton(enabled=!active,onClick={select("uninstall")}){Text(prefs.tr("卸载"))}
        }
    }
    if(offer==null) error?.let{Failure(it,prefs::tr){attempt++}}
    offer?.let { chosen->
        PluginReview(prefs,chosen,active,error,{offer=null}) {
            active=true
            scope.launch {
                try {
                    val removing=JSONObject(chosen.description()).optBoolean("personal")
                    sourceCall(context,prefs.proxy){s,r->s.applyPluginChange(context, chosen, r)}
                    prefs.displayOrder.clear();offer=null
                    if(removing) leave() else {attempt++;updated()}
                } catch(e:CancellationException){throw e}
                catch(_:Exception){error="站点加载失败，请重试"}
                finally{active=false}
            }
        }
    }
}
