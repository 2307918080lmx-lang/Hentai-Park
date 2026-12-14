package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

/** 合并连续输入。退出页面也会排完最后一次写入；并行编辑冲突保留输入供重试。 */
internal class DraftWriter(initial:String, private val write:(String,String)->Unit) {
    @Volatile private var latest=initial
    private var committed=initial
    private val mutex=Mutex()
    private val changes=Channel<Unit>(Channel.CONFLATED)
    var failed by mutableStateOf(false)
        private set
    private val worker=
        CoroutineScope(Dispatchers.Main.immediate).launch {
            for (change in changes) flush()
        }
    fun change(value:String) { latest=value; changes.trySend(Unit) }
    suspend fun flush():Boolean = mutex.withLock {
        val next=latest
        try {
            if (committed != next) {
                withContext(Dispatchers.IO) { write(next,committed) }
                committed=next
            }
            failed=false
            true
        } catch (_: StorageException) { failed=true; false }
    }
    suspend fun reset(value:String)=mutex.withLock {latest=value;committed=value}
    fun close(after:()->Unit={}) { changes.close();worker.invokeOnCompletion {after()} }
}

internal fun readTavernFile(context: android.content.Context, uri: android.net.Uri): ByteArray {
    val bytes = java.io.ByteArrayOutputStream()
    requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
        val buffer = ByteArray(16384)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= 12 * 1024 * 1024)
            bytes.write(buffer, 0, count)
        }
    }
    return bytes.toByteArray()
}

@Composable
internal fun TavernBar(
    prefs: ReaderPreferences,
    title: String,
    back: () -> Unit,
    enabled: Boolean = true,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        ParkBackButton(prefs, enabled, back)
        ParkBarTitle(title)
        actions()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TavernLibrary(store:ProgressStore,prefs:ReaderPreferences,initialSession:String?,leave:()->Unit) {
    var session by rememberSaveable { mutableStateOf(initialSession) }
    var currentChat by remember {mutableStateOf<TavernChat?>(null)}
    var kind by rememberSaveable { mutableStateOf<String?>(null) }
    var uid by rememberSaveable { mutableStateOf<String?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var catalog by remember { mutableStateOf<List<TavernEntry>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var byName by rememberSaveable { mutableStateOf(false) }
    var tree by rememberSaveable { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var resourceMenu by remember { mutableStateOf<String?>(null) }
    var remove by remember { mutableStateOf<TavernEntry?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    var importFailed by remember {mutableStateOf(false)}
    val choose=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri->
        if(uri!=null) scope.launch {
            importFailed=false
            try {
                withContext(Dispatchers.IO) {
                    store.importTavernFile(readTavernFile(context,uri))
                }
                revision++
            } catch(e:CancellationException){throw e} catch(_:Exception){importFailed=true}
        }
    }
    fun closePage() {
        if(initialSession!=null) { leave(); return }
        currentChat=null;session=null; kind=null; uid=null; revision++
    }
    fun enter(chat:TavernChat) {currentChat=chat;session=JSONObject(chat.document()).getString("id")}
    val sid=session
    val type=kind
    if(settings) {TavernSettings(prefs){settings=false};return}
    if(sid!=null) { key(sid) { TavernConversation(store,prefs,sid,currentChat,::closePage) }; return }
    if(type!=null) { key(uid,type) { TavernCard(store,prefs,uid,type,::closePage) }; return }
    BackHandler { leave() }
    LaunchedEffect(revision) {
        failed=false
        try { catalog=withContext(Dispatchers.IO) { store.tavernCatalog() } }
        catch (_:StorageException) { failed=true }
    }
    remove?.let { row ->
        AlertDialog(onDismissRequest = { remove = null },
            title = { Text(prefs.tr("删除已保存的资源？")) },
            text = { Text(row.title + "\n" + prefs.tr("使用此资源的会话需要先删除。")) },
            confirmButton = { TextButton(onClick = {
                remove = null
                scope.launch {
                    try { withContext(Dispatchers.IO) { store.deleteTavernResource(row.id) }; revision++ }
                    catch (_: StorageException.Conflict) { actionError = "请先删除使用此资源的会话" }
                    catch (_: StorageException) { actionError = "删除失败，请重试" }
                }
            }) { Text(prefs.tr("删除")) } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text(prefs.tr("取消")) } })
    }
    actionError?.let { message ->
        AlertDialog(onDismissRequest = { actionError = null }, text = { Text(prefs.tr(message)) },
            confirmButton = { TextButton(onClick = { actionError = null }) { Text(prefs.tr("返回")) } })
    }
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal=16.dp)) {
        TavernBar(prefs, prefs.tr("已保存与会话"), leave) {
            ParkTool(prefs.tr("AI 服务设置"), R.drawable.tune) { settings = true }
        }
        if(importFailed) Text(prefs.tr("酒馆资源格式无效"))
        if(failed) { Failure("加载失败",prefs::tr) {revision++}; return@Column }
        val rows=catalog
        if(rows==null) { CircularProgressIndicator(); return@Column }
        val filtered = remember(rows, query) {
            val term = query.trim()
            rows.filter { (it.title + " " + it.searchTerms).contains(term, ignoreCase = true) }
        }
        val resources = remember(filtered, byName) {
            val order = compareByDescending<TavernEntry> { it.pinned }
            filtered.filter { it.kind != "session" }.sortedWith(
                (if (byName) order.thenBy { it.title.lowercase() } else order.thenByDescending { it.updatedMs }).thenBy { it.id })
        }
        val sessions = remember(filtered) { filtered.filter { it.kind == "session" }.sortedByDescending { it.updatedMs } }
        val sessionRows = remember(sessions,tree) {
            if (!tree) sessions.map { it to 0 } else buildList {
                val ids=sessions.mapTo(mutableSetOf()) { it.id }
                val children=sessions.groupBy { it.parentId }
                val seen=mutableSetOf<String>()
                for (root in sessions.filter { it.parentId !in ids } + sessions) {
                    val pending=ArrayDeque<Pair<TavernEntry,Int>>()
                    pending.add(root to 0)
                    while (pending.isNotEmpty()) {
                        val (row,depth)=pending.removeLast()
                        if (!seen.add(row.id)) continue
                        add(row to depth)
                        children[row.id].orEmpty().asReversed().forEach { pending.add(it to depth+1) }
                    }
                }
            }
        }
        val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
        LazyColumn {
            item {
                ParkSearchInput(query, { query = it }, prefs.tr("搜索"), Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                    ParkTool(prefs.tr("导入"), R.drawable.folder_action) {
                        choose.launch(arrayOf("application/json","image/png","text/plain","application/octet-stream"))
                    }
                    listOf("character" to "角色卡","lorebook" to "世界书").forEach { (k,label)->
                        ParkTool(prefs.tr("新建")+" "+prefs.tr(label), R.drawable.add_action) { uid=null; kind=k }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(prefs.tr("无痕模式"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(prefs.incognito,onCheckedChange={ enabled->scope.launch {
                        try { prefs.setPrivateMode(enabled) } catch (_:StorageException) { failed=true }
                    } })
                }
            }
            for((group,label) in listOf(false to "角色卡与世界书", true to "会话")) {
                item { Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(prefs.tr(label), Modifier.weight(1f).padding(vertical=12.dp), style=MaterialTheme.typography.titleMedium)
                    if (group) ParkFilterChip(tree,{tree=!tree},{Text(prefs.tr("分支会话"))})
                    else Box {
                        ParkTool(prefs.tr("排序"), R.drawable.swap_vertical) { sortMenu = true }
                        DropdownMenu(sortMenu, { sortMenu = false }) {
                            for ((value, label) in listOf(false to "最近更新", true to "名称")) {
                                DropdownMenuItem(text = { Text(prefs.tr(label)) }, onClick = { byName = value; sortMenu = false })
                            }
                        }
                    }
                } }
                val entries = if (group) sessionRows else resources.map { it to 0 }
                if(entries.isEmpty()) item { Text(prefs.tr(if(query.isNotBlank()) "没有找到" else if(group)"还没有会话" else "还没有保存角色卡或世界书")) }
                items(entries,key={it.first.kind + "/" + it.first.id}) { (row,depth) ->
                    val startChat: @Composable () -> Unit = {
                        if (row.kind == "character") TextButton(onClick = { scope.launch {
                            try { enter(withContext(Dispatchers.IO) { store.createTavernChat(row.id, prefs.incognito) }) }
                            catch (_: StorageException) { failed = true }
                        } }) { Text(prefs.tr("开始对话")) }
                    }
                    ListItem(headlineContent = { Text(row.title,Modifier.padding(start=(depth.coerceAtMost(6)*12).dp)) }, supportingContent = if (row.pinned || (largeText && row.kind == "character")) {
                        {
                            Column {
                                if (row.pinned) Text(prefs.tr("置顶"))
                                if (largeText) startChat()
                            }
                        }
                    } else null, trailingContent = {
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            if (!largeText) startChat()
                        if (!group) Box {
                            val description = prefs.tr("更多") + " · " + row.title
                            IconButton(onClick = { resourceMenu = row.id }) {
                                Icon(androidx.compose.ui.res.painterResource(R.drawable.more_action), description)
                            }
                            DropdownMenu(resourceMenu == row.id, { resourceMenu = null }) {
                                DropdownMenuItem(text = { Text(prefs.tr(if (row.pinned) "取消置顶" else "置顶")) }, onClick = {
                                    resourceMenu = null
                                    scope.launch {
                                        try { withContext(Dispatchers.IO) { store.pinTavernResource(row.id, !row.pinned) }; revision++ }
                                        catch (_: StorageException) { actionError = "保存失败，请重试" }
                                    }
                                })
                                DropdownMenuItem(text = { Text(prefs.tr("删除")) }, onClick = { resourceMenu = null; remove = row })
                            }
                        }
                        }
                    },modifier=Modifier.clickable {
                        if(group) session=row.id else { uid=row.id; kind=row.kind }
                    })
                }
            }
        }
    }
}

@Composable
internal fun TavernCard(store:ProgressStore,prefs:ReaderPreferences,uid:String?,kind:String,leave:()->Unit,remote:SourceTavernResource?=null) {
    var editor by remember {mutableStateOf<TavernEditor?>(null)}
    var revision by remember {mutableIntStateOf(0)}
    var failed by remember {mutableStateOf(false)}
    val private=prefs.incognito
    BackHandler { leave() }
    LaunchedEffect(revision) {
        failed=false
        try {editor=withContext(Dispatchers.IO) {remote?.editor(store,private) ?: store.tavernEditor(uid,kind,private)}}
        catch (_:StorageException) {failed=true}
    }
    val current=editor
    if(failed) {Failure("酒馆资源加载失败",prefs::tr) {revision++};return}
    if(current==null) {CircularProgressIndicator();return}
    key(revision,current.key) {
        TavernCardEditor(store,prefs,uid,kind,current,{editor=null;revision++},leave,remote)
    }
}

@Composable
private fun TavernCardEditor(store: ProgressStore, prefs: ReaderPreferences, uid: String?, kind: String,
                             current: TavernEditor, reload: () -> Unit, leave: () -> Unit,remote:SourceTavernResource?) {
    val private=prefs.incognito
    val scope=rememberCoroutineScope()
    var content by remember {mutableStateOf(current.content)}
    var portrait by remember(current) { mutableStateOf(current.portrait) }
    var portraitChanged by remember(current) { mutableStateOf(false) }
    var previousDraft by remember(current) { mutableStateOf(current.content.takeIf { current.recovered }) }
    val writer=remember(current) {
        DraftWriter(current.content) { next,_->
            if (!private) {
                store.writeTavernDraft(current.key,next,previousDraft)
                previousDraft=next
            }
        }
    }
    DisposableEffect(writer) {onDispose {writer.close()}}
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    var beforeRestore by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    var versions by remember { mutableStateOf<List<TavernTextRevision>?>(null) }
    var tools by remember { mutableStateOf(false) }
    fun back() {
        if (saving) return
        val previous=beforeRestore
        if (previous!=null) { content=previous; beforeRestore=null }
        else scope.launch { if (writer.flush()) leave() }
    }
    BackHandler { back() }
    fun update(value: String) {
        content=value
        if (beforeRestore==null) writer.change(value)
    }
    fun save(copy: Boolean) {
        if (saving) return
        saving=true
        scope.launch {
            try {
                val previous = beforeRestore
                if (writer.flush()) {
                    withContext(Dispatchers.IO) {
                        if (previous!=null && uid!=null) store.restoreTavernCard(uid,kind,current.key,content,previous)
                        else if(remote!=null) remote.saveEdit(store,current.key,content,private,copy,portrait.takeIf {private && portraitChanged})
                        else if (private && portraitChanged) store.savePrivateTavernPortrait(uid,current.key,content,requireNotNull(portrait),copy)
                        else if (copy && uid!=null) store.copyTavernCard(uid,kind,current.key,content,private)
                        else store.saveTavernCard(uid,kind,current.key,content,private)
                    }
                    leave()
                }
            } catch (_:StorageException) { saveFailed=true } finally { saving=false }
        }
    }
    versions?.let { history ->
        var expanded by remember { mutableIntStateOf(-1) }
        AlertDialog(onDismissRequest={versions=null},title={Text(prefs.tr("文本版本历史"))},text={
            LazyColumn {
                if (history.isEmpty()) item { Text(prefs.tr("没有找到")) }
                items(history.size) { index ->
                    val revision=history[index]
                    TextButton(onClick={expanded=if(expanded==index)-1 else index}) {
                        Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(revision.savedAt)))
                    }
                    if (expanded==index) {
                        val changes=remember(content,revision) { tavernTextChanges(content,revision.content) }
                        androidx.compose.foundation.text.selection.SelectionContainer { Text(changes) }
                        TextButton(onClick={
                            beforeRestore=content
                            content=revision.content
                            versions=null
                        }) { Text(prefs.tr("应用")) }
                    }
                }
            }
        },confirmButton={TextButton(onClick={versions=null}) {Text(prefs.tr("关闭"))}})
    }
    if (discard) AlertDialog(onDismissRequest={if(!saving)discard=false},title={Text(prefs.tr("丢弃编辑草稿？"))},
        dismissButton={TextButton(enabled=!saving,onClick={discard=false}) {Text(prefs.tr("取消"))}},
        confirmButton={TextButton(enabled=!saving,onClick={
            saving=true
            scope.launch {
                try {
                    if (writer.flush()) {
                        withContext(Dispatchers.IO) { store.discardTavernDraft(current.key,content) }
                        reload()
                    }
                } catch (_:StorageException) { saveFailed=true } finally { discard=false;saving=false }
            }
        }) {Text(prefs.tr("删除"))}})
    var proposal by remember {mutableStateOf(false)}
    if(proposal) {
        TavernProposal(prefs,kind,content,{value->update(value);proposal=false}){proposal=false}
        return
    }
    val card=remember(content){ JSONObject(content) }
    val fields=card.optJSONObject("data")?.takeUnless { kind=="lorebook" && card.has("entries") } ?: card
    val prefix=if(fields===card) emptyList() else listOf("data")
    var editingEntry by remember(current) { mutableStateOf<String?>(null) }
    fun changed(path:List<String>,json:String) {
        update(editTavernField(content,prefix+path,json))
    }
    var rewriting by remember { mutableStateOf<Pair<List<String>,String>?>(null) }
    rewriting?.let { (path,initial) ->
        TavernTextEditor(prefs,initial,"Revise this field of a roleplaying resource: "+path.last(),false,
            { changed(path,JSONObject.quote(it));rewriting=null }) { rewriting=null }
        return
    }
    val context = LocalContext.current
    var importError by remember { mutableStateOf(false) }
    val pickPortrait = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            saving = true
            importError = false
            try {
                if (writer.flush()) {
                    val image = withContext(Dispatchers.IO) {
                        val bytes = readTavernFile(context, uri)
                        if (private) validateTavernPortrait(bytes)
                        else {
                            val previousImage = portrait?.let {
                                java.security.MessageDigest.getInstance("SHA-256").digest(it).joinToString("") { byte -> "%02x".format(byte) }
                            }
                            if(remote!=null) remote.draftPortrait(store,current.key,content,previousDraft,previousImage,bytes)
                            else store.writeTavernPortrait(uid,current.key,content,previousDraft,previousImage,bytes)
                        }
                        bytes
                    }
                    if (!private) previousDraft = content
                    portrait = image
                    portraitChanged = true
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { importError = true }
            finally { saving = false }
        }
    }
    val importEntries = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            saving = true
            importError = false
            try {
                val next = withContext(Dispatchers.IO) { importTavernEntries(content, readTavernFile(context, uri)) }
                update(next)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { importError = true }
            finally { saving = false }
        }
    }
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState())
        .padding(horizontal = ParkGap.page).padding(bottom = ParkGap.page),
        verticalArrangement=Arrangement.spacedBy(10.dp)) {
        TavernBar(prefs, prefs.tr(if(kind=="character") "编辑角色卡" else "编辑世界书"), ::back, !saving) {
            TextButton(enabled=!saving,onClick={save(false)}) {Text(prefs.tr("保存"))}
            if (uid!=null && beforeRestore==null) Box {
                IconButton(enabled=!saving,onClick={tools=true}) {Icon(androidx.compose.ui.res.painterResource(R.drawable.more_action),prefs.tr("更多"))}
                DropdownMenu(expanded=tools,onDismissRequest={tools=false}) {
                    DropdownMenuItem(text={Text(prefs.tr("另存为副本"))},onClick={tools=false;save(true)})
                    if (!private) DropdownMenuItem(text={Text(prefs.tr("文本版本历史"))},onClick={
                        tools=false;saving=true
                        scope.launch {
                            try { versions=withContext(Dispatchers.IO) {store.tavernTextRevisions(uid)} }
                            catch (_:StorageException) { saveFailed=true } finally { saving=false }
                        }
                    })
                }
            }
        }
        ParkTool(prefs.tr("AI 创作"), R.drawable.edit_action, enabled = !saving) { proposal = true }
        if (current.recovered && beforeRestore==null) {
            Text(prefs.tr("已恢复编辑草稿"))
            TextButton(enabled=!saving,onClick={discard=true}) {Text(prefs.tr("删除"))}
        }
        if(saveFailed || writer.failed) Text(prefs.tr("保存失败，请重试"))
        if (kind == "character") {
            val bytes = portrait
            val preview by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, bytes) {
                value = bytes?.let { raw -> withContext(Dispatchers.Default) {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(raw,0,raw.size,options)
                    options.inJustDecodeBounds = false
                    options.inSampleSize = 1
                    while (maxOf(options.outWidth,options.outHeight) / options.inSampleSize > 400) options.inSampleSize *= 2
                    BitmapFactory.decodeByteArray(raw,0,raw.size,options)?.asImageBitmap()
                } }
            }
            preview?.let { Image(it,prefs.tr("头像"),Modifier.size(80.dp,100.dp)) }
            TextButton(enabled=!saving && beforeRestore==null,onClick={pickPortrait.launch(arrayOf("image/png"))}) {
                Text(prefs.tr("头像"))
            }
            if (importError) Text(prefs.tr("导入失败，请检查文件格式"),color=MaterialTheme.colorScheme.error)
        }
        val labels=if(kind=="character") listOf("name" to "名称","description" to "描述","personality" to "性格","first_mes" to "开场白")
            else listOf("name" to "名称")
        labels.forEach { (field,label)->
            OutlinedTextField(fields.optString(field),{changed(listOf(field),JSONObject.quote(it))},Modifier.fillMaxWidth(),enabled=!saving,label={Text(prefs.tr(label))},
                trailingIcon=if(field!="name") {{ TextButton(enabled=!saving,onClick={rewriting=listOf(field) to fields.optString(field)}) {Text(prefs.tr("AI 创作"))} }} else null)
        }
        if (kind=="character") {
            Text(prefs.tr("其他开场白"),style=MaterialTheme.typography.titleSmall)
            val greetings=fields.optJSONArray("alternate_greetings") ?: JSONArray()
            for (i in 0 until greetings.length()) {
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    OutlinedTextField(greetings.optString(i),{changed(listOf("alternate_greetings",i.toString()),JSONObject.quote(it))},
                        Modifier.weight(1f),enabled=!saving,label={Text(prefs.tr("开场白")+" "+(i+2))})
                    TextButton(enabled=!saving,onClick={
                        val next=JSONArray(greetings.toString());next.remove(i)
                        changed(listOf("alternate_greetings"),next.toString())
                    }) {Text(prefs.tr("移除"))}
                }
            }
            TextButton(enabled=!saving,onClick={
                if (fields.optJSONArray("alternate_greetings") != null) changed(listOf("alternate_greetings","-"),JSONObject.quote(""))
                else changed(listOf("alternate_greetings"),JSONArray().put("").toString())
            }) { Text(prefs.tr("新增")) }
        }
        if(kind=="lorebook") {
            val array=fields.optJSONArray("entries")
            val map=fields.optJSONObject("entries")
            val ids=if(map==null) (0 until (array?.length()?:0)).map {it.toString()} else map.keys().asSequence().toList()
            editingEntry?.let { id ->
                val entry=map?.optJSONObject(id) ?: id.toIntOrNull()?.let { array?.optJSONObject(it) }
                if (entry!=null) LoreEntryDialog(entry,prefs,{ editingEntry=null }) { edits ->
                    val path=prefix+listOf("entries",id)
                    update(edits.entries.fold(content) { value, (field, json) -> editTavernField(value,path+field,json) })
                    editingEntry=null
                }
            }
            TextButton(enabled=!saving,onClick={importEntries.launch(arrayOf("application/json","text/plain","application/octet-stream"))}) {
                Text(prefs.tr("导入世界书词条"))
            }
            if (importError) Text(prefs.tr("导入失败，请检查文件格式"),color=MaterialTheme.colorScheme.error)
            if (ids.isNotEmpty()) LorePreview(content,prefs)
            ids.forEach { entryId ->
                val entry = map?.optJSONObject(entryId) ?: entryId.toIntOrNull()?.let { array?.optJSONObject(it) }
                if (entry != null) {
                    val path = listOf("entries",entryId)
                    val keyField = if (entry.has("key") && !entry.has("keys")) "key" else "keys"
                    val keywords = entry.optJSONArray(keyField)
                    val values = (0 until (keywords?.length() ?: 0)).joinToString("\n") { keywords!!.optString(it) }
                    OutlinedTextField(entry.optString("content"),{changed(path+"content",JSONObject.quote(it))},
                        Modifier.fillMaxWidth(),enabled=!saving,label={Text(prefs.tr("世界书词条"))})
                    OutlinedTextField(values,{changed(path+keyField,JSONArray(it.split('\n')).toString())},
                        Modifier.fillMaxWidth(),enabled=!saving,label={Text(prefs.tr("关键词"))})
                    Row {
                        TextButton(modifier=Modifier.weight(1f),enabled=!saving,onClick={editingEntry=entryId}) {
                            Text(prefs.tr("编辑世界书词条"))
                        }
                        TextButton(enabled=!saving,onClick={update(removeTavernField(content,prefix+path))}) {
                            Text(prefs.tr("移除"))
                        }
                    }
                }
            }
            TextButton(enabled=!saving,onClick={
                val entry=JSONObject().put("keys",JSONArray()).put("content","").put("enabled",true)
                if(map!=null) {var i=0;while(map.has(i.toString())) i++;changed(listOf("entries",i.toString()),entry.toString())}
                else if(array!=null) changed(listOf("entries","-"),entry.toString())
                else changed(listOf("entries"),JSONArray().put(entry).toString())
            }) {Text(prefs.tr("新世界书词条"))}
        }
    }
}

@Composable
private fun LoreEntryDialog(entry: JSONObject, prefs: ReaderPreferences, back: () -> Unit,
                            apply: (Map<String,String>) -> Unit) {
    fun array(vararg names: String) = names.firstNotNullOfOrNull(entry::optJSONArray).strings().joinToString(", ")
    fun option(key: String) = entry.opt(key)?.takeUnless { it==JSONObject.NULL } ?: entry.optJSONObject("extensions")?.opt(key)
    var name by remember { mutableStateOf(entry.opt("comment")?.takeUnless { it==JSONObject.NULL }?.toString()
        ?: entry.optString("name")) }
    var keys by remember { mutableStateOf(array("keys","key")) }
    var body by remember { mutableStateOf(entry.optString("content")) }
    var secondary by remember { mutableStateOf(array("secondary_keys","keysecondary","secondaryKeys")) }
    val initialEnabled=entry.opt("enabled")!=false && entry.opt("disable")!=true
    var enabled by remember { mutableStateOf(initialEnabled) }
    var advanced by remember { mutableStateOf(false) }
    val flags=listOf("constant" to "常驻","selective" to "次关键词","useProbability" to "概率")
    val numbers=listOf("priority" to "优先级","insertion_order" to "插入顺序","probability" to "概率","scanDepth" to "扫描深度")
    val switches=remember { mutableStateMapOf(*flags.map { (key,_) -> key to (option(key)==true) }.toTypedArray()) }
    val values=remember { mutableStateMapOf(*numbers.map { (key,_) ->
        key to (option(key)?.takeUnless { it==JSONObject.NULL }?.toString().orEmpty())
    }.toTypedArray()) }
    var invalid by remember { mutableStateOf<String?>(null) }
    fun serializeKeys(text: String) = JSONArray(text.split(',', '，').map(String::trim).filter(String::isNotEmpty)).toString()
    fun save() {
        val edits=linkedMapOf(
            "comment" to JSONObject.quote(name), "keys" to serializeKeys(keys), "content" to JSONObject.quote(body),
            "secondary_keys" to serializeKeys(secondary)
        )
        for ((key,_) in flags) if (switches[key]!=(option(key)==true)) edits[key]=(switches[key]==true).toString()
        if (enabled!=initialEnabled) {
            edits["enabled"]=enabled.toString()
            if (entry.has("disable")) edits["disable"]=(!enabled).toString()
        }
        for ((key,_) in numbers) {
            val raw=values.getValue(key).trim()
            if (raw.isEmpty()) continue
            val number=raw.toLongOrNull()
            if (number==null || key=="probability" && number !in 0L..100L || key=="scanDepth" && number !in 0L..1000L) {
                invalid=key
                advanced=true
                return
            }
            edits[key]=number.toString()
        }
        for ((alias, canonical) in listOf("key" to "keys","keysecondary" to "secondary_keys",
                                          "secondaryKeys" to "secondary_keys","order" to "insertion_order")) {
            if (entry.has(alias)) edits[canonical]?.let { edits[alias]=it }
        }
        apply(edits)
    }
    AlertDialog(onDismissRequest=back,title={
        Column {
            Text(prefs.tr("编辑世界书词条"))
            if (invalid!=null) Text(prefs.tr("数值无效"),style=MaterialTheme.typography.bodyMedium,
                color=MaterialTheme.colorScheme.error)
        }
    },text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name,{ name=it },Modifier.fillMaxWidth(),label={ Text(prefs.tr("名称")) })
            OutlinedTextField(keys,{ keys=it },Modifier.fillMaxWidth(),label={ Text(prefs.tr("关键词")) })
            OutlinedTextField(body,{ body=it },Modifier.fillMaxWidth(),minLines=3,label={ Text(prefs.tr("内容")) })
            TextButton(onClick={ advanced=!advanced }) { Text(prefs.tr("触发规则")) }
            if (advanced) {
                OutlinedTextField(secondary,{ secondary=it },Modifier.fillMaxWidth(),label={ Text(prefs.tr("次关键词")) })
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,
                    verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Text(prefs.tr("启用"),Modifier.weight(1f))
                    Switch(enabled,{ enabled=it })
                }
                for ((key,label) in flags) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,
                    verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Text(prefs.tr(label),Modifier.weight(1f))
                    Switch(switches[key]==true,{ switches[key]=it })
                }
                for ((key,label) in numbers) OutlinedTextField(values.getValue(key),{
                    values[key]=it
                    if (invalid==key) invalid=null
                },Modifier.fillMaxWidth(),label={ Text(prefs.tr(label)) },singleLine=true,isError=invalid==key,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
            }
        }
    },dismissButton={ TextButton(onClick=back) { Text(prefs.tr("取消")) } },
        confirmButton={ TextButton(onClick=::save) { Text(prefs.tr("保存")) } })
}

@Composable
private fun LorePreview(content: String, prefs: ReaderPreferences) {
    var opened by remember { mutableStateOf(false) }
    var sample by remember { mutableStateOf("") }
    var result by remember(content,sample) { mutableStateOf<JSONObject?>(null) }
    var failed by remember(content,sample) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    TextButton(onClick={opened=true}) { Text(prefs.tr("测试触发")) }
    if (opened) AlertDialog(onDismissRequest={opened=false},title={Text(prefs.tr("测试触发"))},text={
        LazyColumn {
            item {
                OutlinedTextField(sample,{sample=it},Modifier.fillMaxWidth(),enabled=!busy,label={Text(prefs.tr("消息"))})
                TextButton(enabled=!busy,onClick={
                    scope.launch {
                        busy=true
                        try {
                            val raw=withContext(Dispatchers.Default) { previewTavernBook(content,sample) }
                            result=JSONObject(raw); failed=false
                        } catch (_: StorageException) { failed=true }
                        finally { busy=false }
                    }
                }) { Text(prefs.tr("测试触发")) }
                if (failed) Text(prefs.tr("加载失败"),color=MaterialTheme.colorScheme.error)
            }
            result?.let { report ->
                item { Text(prefs.tr("本轮匹配 {count} 条世界书",mapOf("count" to report.getInt("count").toString()))) }
                val rows=report.getJSONArray("explanations")
                items(rows.length()) { i -> LoreMatchRow(rows.getJSONObject(i),prefs) }
            }
        }
    },confirmButton={TextButton(onClick={opened=false}) {Text(prefs.tr("返回"))}})
}
