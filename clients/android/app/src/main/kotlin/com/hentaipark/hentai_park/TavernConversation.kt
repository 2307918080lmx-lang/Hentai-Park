package com.hentaipark.hentai_park

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

private fun op(action:String,vararg fields:Pair<String,Any>)=JSONObject().put("action",action).apply {
    fields.forEach {(key,value)->put(key,value)}
}.toString()

@Composable
internal fun TavernConversation(store:ProgressStore,prefs:ReaderPreferences,id:String,initial:TavernChat?,leave:()->Unit) {
    var chat by remember {mutableStateOf(initial)}
    var retry by remember {mutableIntStateOf(0)}
    var failed by remember {mutableStateOf(false)}
    LaunchedEffect(retry) {
        if(chat==null) try {
            failed=false
            chat=withContext(Dispatchers.IO){store.openTavernChat(id,prefs.incognito)}
        } catch(_:StorageException){failed=true}
    }
    BackHandler {leave()}
    val handle=chat
    if(handle==null){if(failed)Failure("加载失败",prefs::tr){retry++} else CircularProgressIndicator();return}
    ChatPane(store,prefs,handle,leave)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatPane(store:ProgressStore,prefs:ReaderPreferences,chat:TavernChat,leave:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var doc by remember {mutableStateOf(JSONObject(chat.document()))}
    var input by remember {mutableStateOf(doc.optString("inputDraft"))}
    val writer=remember {DraftWriter(input){value,old->chat.change(op("input","text" to value,"expected" to old))}}
    var job by remember {mutableStateOf<Job?>(null)}
    var pendingFinish by remember { mutableStateOf<String?>(null) }
    var draft by remember {mutableStateOf("")}
    var plan by remember {mutableStateOf<JSONObject?>(null)}
    var menu by remember {mutableStateOf(false)}
    var dialog by remember {mutableStateOf("")}
    var editingMessage by remember { mutableStateOf<Pair<Int,JSONObject>?>(null) }
    var committing by remember { mutableStateOf(false) }
    var fault by remember {mutableStateOf("")}
    val list=rememberLazyListState()
    val messages=doc.getJSONArray("messages")
    val busy=job!=null || committing || pendingFinish!=null
    var branch by remember(chat) { mutableStateOf<TavernChat?>(null) }
    val changes=remember(chat) { Mutex() }
    suspend fun change(operation:String) = changes.withLock {
        doc=withContext(Dispatchers.IO){JSONObject(chat.change(operation))}
    }
    DisposableEffect(chat) {onDispose {
        val running=job
        running?.cancel()
        writer.close { if(running==null) chat.close() else running.invokeOnCompletion {chat.close()} }
    }}
    val child=branch
    if (child!=null) {
        key(child) { ChatPane(store,prefs,child) { branch=null } }
        return
    }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle,chat) {
        val observer=LifecycleEventObserver { _,event ->
            if (event==Lifecycle.Event.ON_PAUSE) scope.launch {
                writer.flush()
                try {
                    changes.withLock {
                        if (job!=null && doc.optJSONObject("pendingReply")!=null) {
                            val checkpoint=op("checkpoint","text" to draft)
                            doc=withContext(Dispatchers.IO) { JSONObject(chat.change(checkpoint)) }
                        }
                    }
                } catch (_:StorageException) { fault="保存失败，请重试" }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val export = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if(uri!=null) scope.launch {
            try {
                if (!writer.flush()) return@launch
                withContext(Dispatchers.IO) {
                    val bytes = chat.exportSession()
                    requireNotNull(context.contentResolver.openOutputStream(uri,"wt")).use { it.write(bytes) }
                }
                android.widget.Toast.makeText(context,prefs.tr("已导出"),android.widget.Toast.LENGTH_SHORT).show()
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { fault="导出失败，请重试" }
        }
    }
    fun commit(operation:String) {
        if (committing) return
        committing=true
        scope.launch {
            try {
                change(operation)
                editingMessage=null;dialog="";fault=""
            } catch (e:CancellationException) { throw e }
            catch (_:StorageException) { fault="保存失败，请重试" }
            finally { committing=false }
        }
    }
    suspend fun saveReply(): Boolean {
        val status=pendingFinish ?: return true
        return try {
            change(op("finish","text" to draft,"status" to status))
            pendingFinish=null;draft="";fault=""
            true
        } catch(_:StorageException) { fault="回复暂存于当前页面，保存失败，请重试";false }
    }
    fun back() {scope.launch {
        job?.cancelAndJoin()
        if(!committing && saveReply() && writer.flush()) leave()
    }}
    fun generate(mode:String) {
        if(job!=null || pendingFinish!=null)return
        job=scope.launch {
            var begun=false
            var status="complete"
            val follow=!list.canScrollForward || mode=="reply"
            try {
                if(!writer.flush()) return@launch
                val cfg=TavernService.config(context)
                if(cfg.optString("baseUrl").isBlank()||cfg.optString("model").isBlank()){
                    fault="请先在酒馆设置中配置 AI 服务";return@launch
                }
                fault="";draft=""
                change(op("begin","mode" to mode,"text" to input));begun=true
                input=doc.optString("inputDraft");writer.reset(input)
                if (cfg.isNull("systemPrompt")) cfg.put("systemPrompt",prefs.tr("生成的所有内容请使用简体中文回复。"))
                val locale=prefs.copy.locale()
                val info=withContext(Dispatchers.IO){
                    val terms=context.assets.open("worldbook_terms/"+locale+".json").bufferedReader().use {JSONObject(it.readText()).getJSONObject("terms").toString()}
                    JSONObject(chat.prompt(cfg.toString(),terms,mode))
                }
                plan=info
                var last=0L
                if(follow && messages.length()>0) list.scrollToItem(messages.length()-1)
                TavernService.generate(context,prefs,info.getJSONArray("messages")){part->
                    draft+=part
                    val now=SystemClock.elapsedRealtime()
                    if(now-last>=2000) {change(op("checkpoint","text" to draft));last=now}
                }
            } catch(e:CancellationException){status="cancelled";throw e}
              catch(_:Exception){status="error";fault="生成失败，请检查模型连接后重试"}
            finally {
                withContext(NonCancellable){
                    if(begun)try {change(op("finish","text" to draft,"status" to status));draft=""}
                    catch(_:StorageException){pendingFinish=status;fault="回复暂存于当前页面，保存失败，请重试"}
                    job=null
                }
            }
        }
    }
    if (dialog=="summary") {
        val original=remember { buildList {
            add(doc.optString("memory"))
            for (i in 0 until messages.length()) {
                val m=messages.getJSONObject(i)
                add(m.optString("name").ifBlank { m.optString("role") }+": "+m.optString("content"))
            }
        }.joinToString("\n") }
        TavernTextEditor(prefs,original,"Summarize established events, characters, relationships and unresolved goals into concise story memory. Do not invent events.",true,
            {commit(op("details","memory" to it))}) {dialog=""}
        if(fault.isNotBlank()) Text(prefs.tr(fault))
        return
    }
    BackHandler {back()}
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal=16.dp)) {
        TavernBar(prefs, doc.getString("title"), ::back) {
            if (!prefs.incognito) IconButton(onClick = { dialog="delete" }, enabled = !busy) {
                Icon(painterResource(R.drawable.delete_action), prefs.tr("删除"))
            }
            Box {
                IconButton(onClick = { menu=true }, enabled = !busy) {
                    Icon(painterResource(R.drawable.more_action), prefs.tr("更多"))
                }
                DropdownMenu(menu,{menu=false}){
                    DropdownMenuItem(text={Text(prefs.tr("导出会话"))},onClick={menu=false;export.launch("conversation.json")})
                    for((id,label) in listOf("summary" to "生成会话摘要","rename" to "重命名","tags" to "标签","persona" to "用户人格","details" to "会话笔记","books" to "关联世界书","cast" to "选择发言角色","prompt" to "本轮提示词")){
                        DropdownMenuItem(text={Text(prefs.tr(label))},onClick={menu=false;dialog=id},enabled=id!="prompt"||plan!=null)
                    }
                }
            }
        }
        if(doc.has("parentId")) Text(prefs.tr("分支会话"), style = MaterialTheme.typography.labelLarge)
        TavernRecipientNotice(prefs, conversation=true)
        if (prefs.incognito) Text(prefs.tr("无痕模式下此会话不会保存。"))
        HorizontalDivider(Modifier.padding(top = ParkGap.s), color = MaterialTheme.colorScheme.outlineVariant)
        LazyColumn(Modifier.weight(1f),state=list){
            items(messages.length()){i->
                val m=messages.getJSONObject(i)
                Text(m.optString("name"),style=MaterialTheme.typography.labelMedium,modifier=Modifier.padding(top=8.dp))
                Text(m.optString("content"))
                FlowRow {
                    var messageMenu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(enabled = !busy, onClick = { messageMenu = true }) {
                            Icon(painterResource(R.drawable.more_action), prefs.tr("更多"))
                        }
                        DropdownMenu(messageMenu,{messageMenu=false}) {
                            for ((action,label) in listOf("editMessage" to "编辑消息","deleteMessage" to "删除","rollback" to "回滚到此处")) {
                                if (action!="rollback" || i<messages.length()-1) DropdownMenuItem(text={Text(prefs.tr(label))},onClick={
                                    messageMenu=false;editingMessage=i to m;dialog=action;fault=""
                                })
                            }
                        }
                    }
                    TextButton(enabled=!busy,onClick={scope.launch {
                        try {if(writer.flush()) branch=withContext(Dispatchers.IO){chat.branch(i.toUInt())}}
                        catch(_:StorageException){fault="保存失败，请重试"}
                    }}){Text(prefs.tr("分支会话"))}
                    if((doc.optJSONObject("alternatives")?.optJSONArray(i.toString())?.length()?:0)>0)
                        TextButton(enabled=!busy,onClick={scope.launch {
                            try {change(op("alternative","index" to i))}catch(_:StorageException){fault="保存失败，请重试"}
                        }}){Text(prefs.tr("切换候选回复"))}
                }
            }
        }
        if (!busy && list.canScrollForward && messages.length()>0)
            TextButton(onClick={scope.launch { list.animateScrollToItem(messages.length()-1) }}) { Text(prefs.tr("回到底部")) }
        if(draft.isNotEmpty()) Text(draft,Modifier.heightIn(max=156.dp).verticalScroll(rememberScrollState()))
        if(pendingFinish!=null) TextButton(enabled=!committing,onClick={scope.launch {
            committing=true
            try { saveReply() } finally { committing=false }
        }}) {Text(prefs.tr("重试"))}
        if(writer.failed) TextButton(onClick={scope.launch{writer.flush()}}){Text(prefs.tr("保存失败，请重试"))}
        if(fault.isNotEmpty()) Text(prefs.tr(fault))
        OutlinedTextField(input,{input=it;writer.change(it)},Modifier.fillMaxWidth(),enabled=!busy,label={Text(prefs.tr("输入消息"))})
        Row {
            if(job!=null) TextButton(onClick={job?.cancel()}){Text(prefs.tr("取消"))}
            else if (!busy) {
                TextButton(enabled=input.isNotBlank(),onClick={generate("reply")}){Text(prefs.tr("发送"))}
                if(messages.optJSONObject(messages.length()-1)?.optString("role")=="assistant"){
                    TextButton(onClick={generate("regenerate")}){Text(prefs.tr("重新生成"))}
                    TextButton(onClick={generate("continuation")}){Text(prefs.tr("续写"))}
                }
            }
        }
    }
    if(dialog=="delete") AlertDialog(onDismissRequest={dialog=""},title={Text(prefs.tr("删除会话？"))},text={Text(prefs.tr("会话中的消息将被删除。"))},
        dismissButton={TextButton(onClick={dialog=""}){Text(prefs.tr("取消"))}},
        confirmButton={TextButton(onClick={scope.launch {
            try {if(writer.flush()){withContext(Dispatchers.IO){store.deleteTavernSession(doc.getString("id"))};leave()}}
            catch(_:StorageException){dialog="";fault="删除失败，请重试"}
        }}){Text(prefs.tr("删除"))}})
    if(dialog in setOf("rename","tags","persona","editMessage")) {
        val target=editingMessage
        val title=when(dialog) {
            "rename" -> "名称"
            "tags" -> "标签"
            "persona" -> "用户人格"
            else -> "编辑消息"
        }
        val field=when(dialog) { "rename" -> "title"; "tags" -> "tags"; else -> "userName" }
        var value by remember(dialog,target) { mutableStateOf(if(dialog=="editMessage") target?.second?.optString("content").orEmpty() else doc.optString(field)) }
        var description by remember(dialog) { mutableStateOf(doc.optString("persona")) }
        val dismiss={ if(!committing) {dialog="";editingMessage=null} }
        AlertDialog(onDismissRequest=dismiss,title={Text(prefs.tr(title))},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value,{value=it},label={Text(prefs.tr(if(dialog=="persona") "名称" else title))})
                if(dialog=="persona") OutlinedTextField(description,{description=it},label={Text(prefs.tr("角色设定"))})
                if(fault.isNotBlank()) Text(prefs.tr(fault))
            }
        },confirmButton={TextButton(enabled=!committing && (dialog !in setOf("editMessage","rename") || value.isNotBlank()),onClick={
            when(dialog) {
                "editMessage" -> target?.let { (index,message) -> commit(op("editMessage","index" to index,"expected" to message,"text" to value)) }
                "rename" -> commit(op("rename","title" to value))
                "tags" -> commit(op("details","tags" to value.trim()))
                else -> commit(op("details","userName" to value.trim().ifEmpty { "User" },"persona" to description))
            }
        }){Text(prefs.tr("保存"))}},dismissButton={TextButton(onClick=dismiss,enabled=!committing){Text(prefs.tr("取消"))}})
    }
    if (dialog=="deleteMessage" || dialog=="rollback") editingMessage?.let { (index,message) ->
        val keep=dialog=="rollback"
        val dismiss={ if(!committing) {dialog="";editingMessage=null} }
        AlertDialog(onDismissRequest=dismiss,title={Text(prefs.tr(if(keep) "回滚到此处？" else "删除消息？"))},
            text={Column { Text(prefs.tr(if(keep) "保留此条消息，删除后续消息。若要保留原对话，请选择从此处分支。" else "将删除此条及后续消息。"))
                if(fault.isNotBlank()) Text(prefs.tr(fault)) }},
            confirmButton={TextButton(enabled=!committing,onClick={commit(op("truncate","index" to index,"expected" to message,"keep" to keep))}) {
                Text(prefs.tr(if(keep) "回滚" else "删除"))
            }},dismissButton={TextButton(enabled=!committing,onClick=dismiss){Text(prefs.tr("取消"))}})
    }
    if(dialog=="details") {
        var notes by remember {mutableStateOf(doc.optString("notes"))}
        var memory by remember {mutableStateOf(doc.optString("memory"))}
        AlertDialog(onDismissRequest={dialog=""},title={Text(prefs.tr("会话笔记"))},text={Column {
            OutlinedTextField(notes,{notes=it},label={Text(prefs.tr("会话笔记"))})
            OutlinedTextField(memory,{memory=it},label={Text(prefs.tr("会话记忆"))})
        }},confirmButton={TextButton(onClick={scope.launch {
            try {change(op("details","notes" to notes,"memory" to memory));dialog=""}
            catch(_:StorageException){fault="保存失败，请重试"}
        }}){Text(prefs.tr("保存"))}})
    }
    if(dialog=="books") {
        TavernBooks(store,prefs,doc.getJSONArray("books"),{dialog=""}) { expected,uids ->
            change(op("books","expected" to expected,"uids" to uids))
            dialog=""
        }
    }
    if(dialog=="cast") {
        var rows by remember {mutableStateOf<List<TavernEntry>?>(null)}
        LaunchedEffect(Unit){try { rows=withContext(Dispatchers.IO){store.tavernCatalog().filter { it.kind=="character" }} }
            catch(_:StorageException){fault="加载失败";dialog=""}}
        AlertDialog(onDismissRequest={dialog=""},title={Text(prefs.tr("选择发言角色"))},text={LazyColumn{
            items(rows.orEmpty().size){i->
                val item=rows.orEmpty()[i]
                val selected=item.id==doc.optString("speaker").ifEmpty{doc.getString("resourceUid")}
                ListItem(headlineContent={Text(item.title)},leadingContent={RadioButton(selected,{scope.launch{
                    try {change(op("speaker","uid" to item.id.takeUnless{it==doc.getString("resourceUid")}.orEmpty()));dialog=""}
                    catch(_:StorageException){fault="保存失败，请重试"}
                }})})
            }
        }},confirmButton={TextButton(onClick={dialog=""}){Text(prefs.tr("返回"))}})
    }
    if(dialog=="prompt" && plan!=null) {
        val trace=plan!!.getJSONArray("explanations")
        AlertDialog(onDismissRequest={dialog=""},title={Text(prefs.tr("本轮提示词"))},text={LazyColumn{
            items(trace.length()){i->
                val e=trace.getJSONObject(i)
                LoreMatchRow(e,prefs)
            }
            val prompt=plan!!.getJSONArray("messages")
            items(prompt.length()){i->Text(prompt.getJSONObject(i).optString("content"))}
        }},confirmButton={TextButton(onClick={dialog=""}){Text(prefs.tr("返回"))}})
    }
}

@Composable
internal fun LoreMatchRow(e: JSONObject, prefs: ReaderPreferences) {
    val label=mapOf("keyword" to "关键词","constant" to "常驻","budget" to "超出词条预算","miss" to "关键词未命中",
        "probability" to "概率未通过","disabled" to "已停用","unsupported" to "规则未支持","secondary" to "次关键词条件未满足","empty" to "正文为空")[e.optString("reason")]
    ListItem(headlineContent={Text(e.optString("entry"))},supportingContent={Text(listOfNotNull(label?.let(prefs::tr),e.optString("key").takeIf{it.isNotEmpty()},e.optString("round")).joinToString(" · "))})
}
