package com.hentaipark.hentai_park

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TavernSourceDetail(store: ProgressStore, source: String, id: String, preview: JSONObject?,
                               images: SourceImages?, prefs: ReaderPreferences) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var resource by remember { mutableStateOf<SourceTavernResource?>(null) }
    var summary by remember { mutableStateOf(JSONObject()) }
    var card by remember { mutableStateOf(JSONObject()) }
    var original by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    var favorite by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var sessions by remember { mutableStateOf<List<TavernEntry>?>(null) }
    var active by remember { mutableStateOf<TavernChat?>(null) }
    var sessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var greeting by rememberSaveable { mutableIntStateOf(0) }

    DisposableEffect(Unit) { onDispose { resource?.close() } }
    LaunchedEffect(attempt) {
        loadError = null
        try {
            receiveHandle(context, prefs.proxy, { service, request ->
                val seed = preview?.toString() ?: store.storedWork(source, id) ?: "{}"
                service.tavernResource(store, source, id, seed, request)
            }) { candidate ->
                card = JSONObject(candidate.content())
                summary = JSONObject(candidate.summary())
                saved = candidate.saved()
                original = summary.optString("url")
                resource?.close()
                resource = candidate
            }
            favorite = withContext(Dispatchers.IO) {
                if (prefs.incognito) store.isFavorite(source, id) else store.saveWorkSummary(source, summary.toString(), null)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { resource?.close(); resource = null; loadError = sourceMessage(e) }
    }
    val asset = resource
    if (asset == null) {
        loadError?.let { SourceReadFailure(source, it, prefs) { attempt++ } } ?: CircularProgressIndicator()
        return
    }
    LaunchedEffect(asset) {
        if (original.isBlank() && !asset.saved()) {
            try {
                val detail = sourceCall(context, prefs.proxy) { service, request ->
                    val result = service.browse(source, BrowseMethod.DETAIL, JSONArray().put(id).put(summary).toString(), request)
                    result.confirmation?.close()
                    result.content
                }
                if (detail != null) original = JSONObject(detail).optString("url")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* 原站链接可缺省，已解析的资源仍可操作。 */ }
        }
    }
    fun enter(chat: TavernChat) { active = chat; sessionId = JSONObject(chat.document()).getString("id") }
    val sid = sessionId
    if (sid != null && (active != null || !prefs.incognito)) {
        key(sid) { TavernConversation(store, prefs, sid, active) { active = null; sessionId = null } }
        return
    }
    fun action(failure: String, body: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = ""
        scope.launch {
            try { body() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { notice = failure }
            finally { busy = false }
        }
    }
    suspend fun newChat() {
        receiveHandle(context, prefs.proxy, { _, _ -> asset.startChat(store, prefs.incognito, greeting.toUInt()) }) {
            enter(it)
            if (!prefs.incognito) saved = true
        }
    }
    val format = remember(asset) { asset.format() }
    val picker = rememberLauncherForActivityResult(CreateDocument(if (format == "png") "image/png" else "application/json")) { uri ->
        if (uri != null) action("导出失败，请重试") {
            withContext(Dispatchers.IO) {
                asset.originalFile(context.cacheDir.path).use { file ->
                    File(file.path()).inputStream().use { input ->
                        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output -> input.copyTo(output) }
                    }
                }
            }
            notice = "已导出"
        }
    }
    val title = summary.optString("title")
    val character = summary.optString("tavernKind") == "character"
    val fields = card.optJSONObject("data") ?: card
    val greetings = remember(card) {
        listOf(fields.optString("first_mes")) + fields.optJSONArray("alternate_greetings").let { array ->
            List(array?.length() ?: 0) { array!!.optString(it) }
        }
    }.filter { it.isNotBlank() }
    val book = if(character) fields.optJSONObject("character_book") else if(card.has("entries")) card else fields
    val entries = remember(book) {
        when (val value = book?.opt("entries")) {
            is JSONArray -> value.objects()
            is JSONObject -> value.keys().asSequence().mapNotNull { value.optJSONObject(it) }.toList()
            else -> emptyList()
        }
    }
    var expanded by remember { mutableStateOf(false) }
    var related by rememberSaveable { mutableStateOf(false) }
    var showEntries by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    if(editing) {
        TavernCard(store,prefs,"$source:$id",if(character) "character" else "lorebook",{
            editing=false;attempt++
        },asset)
        return
    }
    if(showEntries) {
        androidx.activity.compose.BackHandler { showEntries=false }
        Column {
            TavernBar(prefs, prefs.tr("世界书词条"), { showEntries = false })
            LazyColumn(contentPadding=PaddingValues(16.dp)) {
                items(entries) { entry ->
                    val keys=entry.optJSONArray("keys")?.strings() ?: entry.optJSONArray("key").strings()
                    val label=entry.optString("comment").ifBlank {entry.optString("name")}.ifBlank { keys.joinToString(", ") }
                    TavernSection(label.ifBlank {prefs.tr("世界书词条")},entry.optString("content"),keys.joinToString(", "))
                }
            }
        }
        return
    }
    if(related) AlertDialog(onDismissRequest={related=false},title={Text(prefs.tr("关联资源"))},text={Column {
        Text(book?.optString("name").orEmpty().ifBlank { prefs.tr("世界书") })
        Text(prefs.tr("该资源没有独立详情页"))
    }},confirmButton={TextButton(onClick={related=false}){Text(prefs.tr("关闭"))}})
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(ParkGap.m)) {
                val cover = summary.optString("cover")
                if (cover.isNotBlank()) OnlinePicture(images, cover, title, prefs, cover = true,
                    sourceBlurred = summary.optBoolean("coverBlurred"), modifier = Modifier.size(112.dp).clip(MaterialTheme.shapes.small))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(ParkGap.s)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Serif,
                        fontWeight = FontWeight.SemiBold)
                    if (character) Button(enabled = !busy, onClick = { action("创建会话失败") {
                        val previous = if (prefs.incognito) emptyList() else withContext(Dispatchers.IO) { asset.sessions(store) }
                        if (previous.isEmpty()) newChat() else sessions = previous
                    } }) { Text(prefs.tr("开始对话")) }
                }
            }
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
                ParkTool(prefs.tr(if (saved) "已保存" else "保存到本地"),
                    if (saved) R.drawable.check_action else R.drawable.nav_downloads, enabled = !busy && !saved) {
                    action("保存失败，请重试") { withContext(Dispatchers.IO) { asset.save(store) }; saved = true }
                }
                ParkTool(prefs.tr("导出原文件"), R.drawable.folder_action, enabled = !busy) {
                    val name = title.map { if (it.isLetterOrDigit() || it in " -_") it else '_' }.joinToString("").take(64).ifBlank { "resource" }
                    picker.launch("$name.$format")
                }
                ParkTool(prefs.tr(if (favorite) "取消应用内收藏" else "应用内收藏"),
                    if (favorite) R.drawable.favorites_selected else R.drawable.nav_favorites, enabled = !busy) {
                    action("保存失败，请重试") {
                        favorite = withContext(Dispatchers.IO) { store.saveWorkSummary(source, summary.toString(), !favorite) }
                    }
                }
                ParkTool(prefs.tr("编辑"), R.drawable.edit_action) { editing = true }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        if(entries.isNotEmpty()) item {
            TextButton(onClick={showEntries=true}){Text(prefs.copy.text("{count} 条世界书词条",mapOf("count" to entries.size.toString())))}
            if(character) {
                TextButton(onClick={related=true}){Text(prefs.tr("查看关联资源"))}
                TextButton(enabled=!busy,onClick={action("关联资源导入失败，请重试"){
                    val fallback=prefs.tr("世界书")
                    withContext(Dispatchers.IO){asset.importRelatedBook(store,fallback)}
                    saved=true;notice="已导入关联资源"
                }}){Text(prefs.tr("导入关联角色卡/世界书"))}
            }
        }
        if (notice.isNotEmpty()) item { Text(prefs.tr(notice)) }
        val url = Uri.parse(original)
        if (url.scheme in listOf("https", "http") && !url.host.isNullOrBlank() && url.userInfo == null) item {
            ParkTool(prefs.tr("打开原站"), R.drawable.open_external) {
                action("无法打开原站，请稍后重试") { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
            }
        }
        if (character) {
            for ((field, label) in listOf("creator_notes" to "作者说明","description" to "角色设定", "personality" to "性格", "scenario" to "场景", "mes_example" to "示例对话")) {
                val value = fields.optString(field)
                if (value.isNotBlank()) item(key=field) { TavernSection(prefs.tr(label),value) }
            }
            if (greetings.isNotEmpty()) item {
                Text(prefs.tr("开场白"), style = MaterialTheme.typography.titleMedium)
                if (greetings.size > 1) Box {
                    TextButton(onClick = { expanded = true }) { Text(prefs.tr("选择开场白")) }
                    DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                        greetings.indices.forEach { i -> DropdownMenuItem(text = {
                            Text(prefs.copy.text("开场白 {number}", mapOf("number" to (i + 1).toString())))
                        }, onClick = { greeting = i; expanded = false }) }
                    }
                }
                Text(greetings.getOrElse(greeting) { greetings.first() })
            }

        }
    }
    sessions?.let { rows ->
        AlertDialog(onDismissRequest = { sessions = null }, title = { Text(prefs.tr("继续对话")) },
            text = { LazyColumn { items(rows, key = { it.id }) { row ->
                TextButton(onClick = { sessions = null; active = null; sessionId = row.id }) { Text(row.title) }
            } } }, confirmButton = {
                TextButton(onClick = { sessions = null; action("创建会话失败") { newChat() } }) { Text(prefs.tr("新建会话")) }
            }, dismissButton = { TextButton(onClick = { sessions = null }) { Text(prefs.tr("取消")) } })
    }
}

@Composable
private fun TavernSection(title:String,body:String,subtitle:String="") {
    var expanded by rememberSaveable(title){mutableStateOf(false)}
    Column {
        TextButton(onClick={expanded=!expanded}) { Text(title,style=MaterialTheme.typography.titleMedium) }
        if(subtitle.isNotEmpty()) Text(subtitle,style=MaterialTheme.typography.bodySmall)
        if(expanded) androidx.compose.foundation.text.selection.SelectionContainer { Text(body) }
    }
}
