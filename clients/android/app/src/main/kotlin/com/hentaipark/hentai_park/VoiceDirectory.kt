package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

private fun snapshotTracks(data:JSONObject):List<VoiceTrack> = data.optJSONArray("chapters").objects().map{row->
    val id=row.getString("id")
    VoiceTrack(id,row.optString("title",id),data.optJSONObject("voiceTrackKinds")?.optString(id,"audio") ?: "audio",
        data.optJSONObject("voiceSubtitles")?.optJSONArray(id).strings())
}
@Composable
internal fun VoiceDirectory(store:ProgressStore,prefs:ReaderPreferences,source:String,work:String,detail:JSONObject,
                           initial:String?,leave:()->Unit){
    val context=LocalContext.current.applicationContext
    val siteReader = rememberSiteReader(prefs)
    val title=detail.getString("title")
    val root=detail.optJSONObject("voiceRoot")
    val scope=rememberCoroutineScope()
    val nodes=remember{mutableStateMapOf<String,JSONObject>()}
    var stack by remember{mutableStateOf(emptyList<String>())}
    val folder=stack.lastOrNull()?.let(nodes::get) ?: root
    var entries by remember(folder?.optString("id")){mutableStateOf<List<JSONObject>?>(null)}
    var active by rememberSaveable{mutableStateOf(initial)}
    var sequence by remember{mutableStateOf(emptyList<VoiceTrack>())}
    var page by remember(folder?.optString("id")){mutableIntStateOf(1)}
    var next by remember(folder?.optString("id")){mutableStateOf(false)}
    var loading by remember(folder?.optString("id")){mutableStateOf(false)}
    LaunchedEffect(source,work){
        if(active!=null){
            try {
                val previous=withContext(Dispatchers.IO){store.storedWork(source,work)}?.let(::JSONObject)
                sequence=previous?.let(::snapshotTracks).orEmpty()
                if(sequence.none { it.id==active }) active=null
            } catch(e:CancellationException){throw e}
            catch(_:Exception){active=null}
        }
    }
    var attempt by remember{mutableIntStateOf(0)}
    var failed by remember{mutableStateOf(false)}
    var attachment by rememberSaveable{mutableStateOf<String?>(null)}
    var attachmentKind by rememberSaveable { mutableStateOf("subtitle") }
    var attachmentName by rememberSaveable { mutableStateOf("") }
    fun back(){
        if(active!=null){active=null;sequence=emptyList()}
        else if(attachment!=null) attachment=null
        else if(stack.isNotEmpty())stack=ArrayList(stack.dropLast(1))
        else leave()
    }
    BackHandler(onBack=::back)
    LaunchedEffect(folder?.optString("id"),attempt,page){
        failed=false;loading=true
        try{
            entries=when {
                folder==null->{
                    val refs=detail.optJSONObject("voiceSubtitles")
                    val chapters=detail.optJSONArray("chapters").objects().ifEmpty{listOf(JSONObject().put("id",detail.optString("singleChapterId").ifBlank{"_"}).put("title",title))}
                    val playable=chapters.map{c->
                        val id=c.getString("id")
                        JSONObject().put("id",id).put("name",c.optString("title",id))
                            .put("type",detail.optJSONObject("voiceTrackKinds")?.optString(id)?.takeIf{it=="video" || it=="audio"} ?: if(detail.optString("voiceMediaForm")=="videoOnly")"video" else "audio")
                            .put("subtitleIds",refs?.optJSONArray(id) ?: JSONArray())
                    }
                    playable+playable.flatMap{it.optJSONArray("subtitleIds").strings()}.distinct().map{
                        JSONObject().put("id",it).put("name",it).put("type","subtitle")
                    }
                }
                folder.optString("type")!="directory"->listOf(folder)
                folder.has("children") && folder.optBoolean("childrenComplete",true)->folder.getJSONArray("children").objects()
                else->{
                    val found=entries.orEmpty().associateByTo(linkedMapOf()){it.getString("id")}
                    val args=JSONArray().put(work).put(folder.getString("id")).put(JSONObject().put("page",page))
                    val value=JSONObject(siteReader.read(context,prefs.proxy){s,r->s.browse(source,BrowseMethod.VOICE_DIRECTORY,args.toString(),r)})
                    val before=found.size
                    val rows=value.getJSONArray("items");require(rows.length()<=1000)
                    for(row in rows.objects()){
                        require(row.getString("id").isNotEmpty() && row.getString("name").isNotEmpty())
                        found.putIfAbsent(row.getString("id"),row)
                    }
                    require(found.size<=10000)
                    next=value.getBoolean("hasNext")
                    require(!next || found.size>before && page<1000)
                    found.values.toList()
                }
            }
        }catch(e:CancellationException){throw e}catch(_:Exception){failed=true}
        finally{loading=false}
    }
    val downloadBook=remember(source,work,title) { DownloadBook(source,work,title,"voice",detail.optString("contentDomain","voice"),null,null) }
    val rows=entries
    val tracks=remember(rows){voiceTracks(rows.orEmpty().map{VoiceSibling(it.getString("id"),it.getString("name"),it.getString("type"),it.optJSONArray("subtitleIds").strings())})}
    var mediaFilter by rememberSaveable(source, work) { mutableStateOf("all") }
    var languageFilter by rememberSaveable(source, work) { mutableStateOf("all") }
    val visibleRows = remember(rows, tracks, mediaFilter, languageFilter, detail) {
        val trackById = tracks.associateBy { it.id }
        val chineseSubs = rows.orEmpty().filter { it.optString("type") == "subtitle" && it.optString("subtitleLanguage") == "zh" }
            .mapTo(mutableSetOf()) { it.getString("id") }
        val mixed = tracks.any { it.kind == "audio" } && tracks.any { it.kind == "video" }
        rows.orEmpty().filter { row ->
            val type = row.getString("type")
            val track = trackById[row.getString("id")]
            val mediaMatches = mediaFilter == "all" || type == mediaFilter || (mediaFilter == "mixed" && mixed && track != null)
            val language = if (track?.captions?.any { it in chineseSubs } == true) "chineseSubtitled"
                else row.optString("voiceLanguageStatus").takeIf { it.isNotBlank() && it != "unknown" }
                    ?: detail.optString("voiceLanguageStatus")
            type == "directory" || mediaMatches && (languageFilter == "all" || track != null && languageFilter == language)
        }
    }
    val selected=active
    if(selected!=null && sequence.any{it.id==selected}){
        VoicePlayer(store,prefs,source,work,title,sequence,selected,null,::back,detail)
        return
    }
    val attachmentId=attachment
    if(attachmentId!=null){
        VoiceAttachment(prefs, source, work, attachmentId, attachmentKind, attachmentName, ::back)
        return
    }
    Column(Modifier.fillMaxSize().systemBarsPadding()){
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.page),
            verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            ParkBarTitle(folder?.optString("name") ?: title)
            BundleDownload(store,prefs,downloadBook)
        }
        if(rows==null && loading)CircularProgressIndicator()
        LazyColumn{
            item {
                SettingChoice(prefs.tr("类型"), mediaFilter, mapOf("all" to "全部", "audio" to "音频", "video" to "视频", "mixed" to "音画混合").mapValues { prefs.tr(it.value) }, true) { mediaFilter = it }
                SettingChoice(prefs.tr("语言"), languageFilter, mapOf("all" to "全部", "chineseSpoken" to "中文配音", "chineseSubtitled" to "中文字幕", "foreignOriginal" to "外语原版").mapValues { prefs.tr(it.value) }, true) { languageFilter = it }
            }
            items(visibleRows,key={it.getString("id")}){row->
                val id=row.getString("id")
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { when(row.getString("type")){
                            "directory"->ParkTool(row.getString("name"), R.drawable.folder_action) { nodes[id]=row;stack=stack+id }
                            "audio","video"->TextButton(onClick={
                                val visibleIds = visibleRows.mapTo(mutableSetOf()) { it.getString("id") }
                                val snapshot=tracks.filter { it.id in visibleIds }
                                scope.launch{
                                    try{
                                        if(!prefs.incognito)withContext(Dispatchers.IO){
                                            val chapters=JSONArray();val kinds=JSONObject();val subs=JSONObject()
                                            snapshot.forEach{t->chapters.put(JSONObject().put("id",t.id).put("title",t.name));kinds.put(t.id,t.kind);subs.put(t.id,JSONArray(t.captions))}
                                            val summary=JSONObject().put("id",work).put("title",title).put("mediaKind","voice").put("chaptersComplete",false)
                                                .put("chapters",chapters).put("voiceTrackKinds",kinds).put("voiceSubtitles",subs)
                                            store.saveWorkSummary(source,summary.toString(),null)
                                        }
                                        sequence=snapshot;active=id
                                    }catch(e:CancellationException){throw e}catch(_:Exception){failed=true}
                                }
                            }){Text(row.getString("name"))}
                            "subtitle", "image", "script" -> {
                                val type = row.getString("type")
                                val name = row.getString("name")
                                if (type != "script" || name.endsWith(".txt", ignoreCase = true)) {
                                    TextButton(onClick = { attachmentKind = type; attachmentName = name; attachment = id }) { Text(name) }
                                } else Text(name, Modifier.padding(12.dp))
                            }
                            else->Text(row.getString("name"),Modifier.padding(12.dp))
                        }
                    }
                    val linked=tracks.find { it.id==id }?.captions.orEmpty()
                    val node=JSONObject().put("id",id).put("name",row.getString("name")).put("type",row.getString("type"))
                    if(linked.isNotEmpty()) node.put("subtitleIds",JSONArray(linked))
                    BundleDownload(store,prefs,downloadBook,node)
                }
        }
        if(failed)item{Failure("站点加载失败，请重试",prefs::tr){attempt++}}
        else if(next)item{TextButton(enabled=!loading,onClick={page++}){Text(prefs.tr("加载更多"))}}
        }
    }
}


@Composable
private fun VoiceAttachment(prefs: ReaderPreferences, source: String, work: String, id: String,
                            kind: String, name: String, leave: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var attempt by remember(id) { mutableIntStateOf(0) }
    var lines by remember(id) { mutableStateOf<List<String>?>(null) }
    var bitmap by remember(id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var failed by remember(id) { mutableStateOf(false) }
    LaunchedEffect(source, work, id, attempt) {
        failed = false
        lines = null
        bitmap = null
        try {
            if (kind == "subtitle") {
                lines = sourceCall(context, prefs.proxy) { s, r -> s.voiceSubtitles(source, work, id, r) }.map { it.text }
            } else {
                val data = sourceCall(context, prefs.proxy) { s, r -> s.voiceAttachment(source, work, id, r) }
                if (kind == "image") bitmap = withContext(Dispatchers.Default) { sampledBitmap(data, 4096) }
                else lines = withContext(Dispatchers.Default) { data.decodeToString(throwOnInvalidSequence = true).lines() }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            ParkBackButton(prefs, onClick = leave)
            ParkBarTitle(name)
        }
        val image = bitmap
        when {
            failed -> Failure("加载失败", prefs::tr) { attempt++ }
            image != null -> ArticleBitmap(image, name, true, maxScale = 4f)
            lines != null -> androidx.compose.foundation.text.selection.SelectionContainer {
                LazyColumn { items(lines.orEmpty()) { Text(it, Modifier.padding(8.dp)) } }
            }
            else -> CircularProgressIndicator()
        }
    }
}
