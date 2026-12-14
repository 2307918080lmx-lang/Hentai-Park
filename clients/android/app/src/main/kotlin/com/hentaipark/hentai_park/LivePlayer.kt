package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

@Composable
internal fun CaptureButton(source:String,work:String,title:String,prefs:ReaderPreferences){
    val context=LocalContext.current
    val running by LiveCaptureService.busy.collectAsState()
    val failures by LiveCaptureService.failures.collectAsState()
    val active=source to work in running
    Column{
        TextButton(onClick={
            if(active)LiveCaptureService.stop(context,source,work)
            else LiveCaptureService.start(context,source,work,title,prefs.tr("正在录制"))
        }){Text(prefs.tr(if(active)"停止录制" else "开始录制"))}
        if(source to work in failures)Text(prefs.tr("录制失败，已保存已有内容"))
    }
}
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun LivePlayer(source:String,work:String,title:String,manifest:JSONObject,prefs:ReaderPreferences){
    val context=LocalContext.current.applicationContext
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val player=remember(source,work){createParkPlayer(context)}
    var failed by remember{mutableStateOf(false)}
    var original by remember(source,work){mutableStateOf<PlaybackConfirmation?>(null)}
    DisposableEffect(original) {
        val ticket = original
        onDispose { ticket?.session?.close() }
    }
    var problem by remember(source,work){mutableStateOf<SourceFailure?>(null)}
    var activeRoute by remember(source,work){mutableStateOf<PlaybackSession?>(null)}
    var ready by remember{mutableStateOf(false)}
    var wanted by rememberSaveable{mutableStateOf(true)}
    var retry by remember{mutableIntStateOf(0)}
    var lines by remember{mutableStateOf(emptyList<VideoLine>())}
    var line by rememberSaveable{mutableIntStateOf(-1)}
    var chat by rememberSaveable{mutableStateOf(false)}
    val hasChat=manifest.optJSONObject("capabilities")?.optBoolean("liveChat")==true
    DisposableEffect(player,lifecycle,source,work){
        val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_STOP){wanted=false;player.pause()}}
        val listener=object:Player.Listener{
            override fun onPlaybackStateChanged(state:Int){if(state==Player.STATE_READY)ready=true}
            override fun onPlayerError(error:PlaybackException){problem=streamFailure(activeRoute);failed=true}
        }
        player.addListener(listener);lifecycle.addObserver(observer)
        onDispose{player.removeListener(listener);lifecycle.removeObserver(observer);player.release()}
    }
    LaunchedEffect(wanted){player.playWhenReady=wanted}
    LaunchedEffect(source,work,retry,line){
        var route:PlaybackSession?=null
        val request=Request()
        val cancel=launch(start=CoroutineStart.UNDISPATCHED){try{awaitCancellation()}finally{request.cancel()}}
        try{
            original=null;problem=null;failed=false;ready=false
            val (choices,address)=withContext(Dispatchers.IO){
                AndroidSources.get(context,prefs.proxy).videoLines(source,work,"_",request).use{media->
                    val choices=media.options();require(choices.isNotEmpty())
                    route=media.play(line.takeIf{it in choices.indices} ?: choices.indexOfFirst{it.preferred}.coerceAtLeast(0),request)
                    choices to requireNotNull(route).localUrl()
                }
            }
            player.awaitVideoSurface()
            activeRoute=route;lines=choices;player.setMediaItem(MediaItem.fromUri(address));player.prepare();player.playWhenReady=wanted
            awaitCancellation()
        }catch(e:CancellationException){throw e}catch(e:Exception){
            if(e is SourceFailure.ConfirmationRequired) original=request.takePlaybackConfirmation()
            problem=e as? SourceFailure
            failed=true
        }
        finally{if(activeRoute===route)activeRoute=null;request.cancel();withContext(NonCancellable+Dispatchers.IO){cancel.cancelAndJoin();route?.revoke();route?.close();request.close()}}
    }
    Column(Modifier.fillMaxSize().padding(horizontal=12.dp)){
        if(failed)SourceRetry(source,prefs,problem,"媒体播放失败",original){retry++}
        else Box(Modifier.fillMaxWidth().aspectRatio(16f/9f)){
            AndroidView(factory={PlayerView(it).apply{this.player=player;useController=false}},modifier=Modifier.fillMaxSize())
            if(chat && hasChat)LiveChat(source,work,prefs)
        }
        Text(title,style=MaterialTheme.typography.titleLarge, fontFamily = androidx.compose.ui.text.font.FontFamily.Serif,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.xs)) {
            ParkTool(prefs.tr(if(wanted)"暂停" else "播放"),
                if (wanted) R.drawable.pause_action else R.drawable.play_action, enabled = ready) { wanted = !wanted }
            CaptureButton(source,work,title,prefs)
            if(lines.size>1){
                var menu by remember{mutableStateOf(false)}
                Box{
                    ParkTool(prefs.tr("画质"), R.drawable.tune) { menu = true }
                    DropdownMenu(menu,{menu=false}){lines.forEachIndexed{i,option->DropdownMenuItem(text={Text(option.label)},onClick={line=i;menu=false})}}
                }
            }
        }
        if(hasChat)Row{
            TextButton(onClick={chat=!chat}){Text(prefs.tr(if(chat)"关闭弹幕" else "开启弹幕"))}
            if(chat)ChatArea(prefs)
        }
    }
}
@Composable
internal fun rememberRecordings(store: ProgressStore, enabled: Boolean, revision: Int): State<Result<List<JSONObject>>?> {
    val running by LiveCaptureService.busy.collectAsState()
    return produceState<Result<List<JSONObject>>?>(null, store, enabled, running to revision) {
        if (!enabled) return@produceState
        do {
            value = try { Result.success(withContext(Dispatchers.IO) { JSONArray(store.liveRecordings()).objects() }) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
            if (running.isNotEmpty()) delay(900)
        } while (running.isNotEmpty())
    }
}

@Composable
internal fun RecordingLibrary(store:ProgressStore,prefs:ReaderPreferences, initialId: String? = null,
    initialVolume: Int = 0, back:()->Unit){
    var retry by remember{mutableIntStateOf(0)}
    var selected by rememberSaveable{mutableStateOf(initialId)}
    var volume by rememberSaveable{mutableIntStateOf(initialVolume)}
    val data by rememberRecordings(store, selected == null, retry)
    fun up(){if(selected!=null && initialId==null)selected=null else back()}
    BackHandler(onBack=::up)
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal=16.dp)){
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            ParkBackButton(prefs, onClick = ::up)
            ParkBarTitle(prefs.tr("录制分卷"))
        }
        if(selected!=null){
            var file by remember(selected,volume){mutableStateOf<BundleFile?>(null)}
            var loadError by remember(selected,volume){mutableStateOf(false)}
            LaunchedEffect(selected,volume,retry){
                try{file=withContext(Dispatchers.IO){store.recordingVolume(requireNotNull(selected),volume.toUInt())};loadError=false}
                catch(e:CancellationException){throw e}catch(_:Exception){loadError=true}
            }
            if(loadError)Failure("无法读取录制文件",prefs::tr){retry++} else file?.let{BundlePlayback(it)} ?: CircularProgressIndicator()
            return@Column
        }
        if(data?.isFailure == true)Failure("无法读取录制文件",prefs::tr){retry++}
        LazyColumn{items(data?.getOrNull().orEmpty(), key={it.getString("id")}){ row ->
            RecordingEntry(store, prefs, row, { retry++ }, showSingleVolume = true) { id, part -> volume=part; selected=id }
        }}
    }
}

@Composable
internal fun RecordingEntry(store: ProgressStore, prefs: ReaderPreferences, row: JSONObject,
    refresh: () -> Unit, showSingleVolume: Boolean = false, play: (String, Int) -> Unit) {
    val id = row.getString("id")
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val running by LiveCaptureService.busy.collectAsState()
    val active = (row.optString("source") to row.optString("work")) in running
    val unavailable = row.optBoolean("unavailable")
    val parts = row.optJSONArray("volumes")
    var deleting by rememberSaveable(id) { mutableStateOf(false) }
    var choosing by rememberSaveable(id) { mutableStateOf(false) }
    var failed by remember(id) { mutableStateOf(false) }
    val status = when (row.optString("status")) {
        "recording" -> "正在录制"; "stopping" -> "正在结束录制"; "finished" -> "录制已完成"
        "interrupted" -> "录制已中断，已保存已有内容"; else -> "录制失败，已保存已有内容"
    }
    val started=remember(row.optString("startedAt")) {
        val raw=row.optString("startedAt")
        val time=runCatching { java.time.OffsetDateTime.parse(raw).atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime() }
            .getOrNull() ?: runCatching { java.time.LocalDateTime.parse(raw) }.getOrNull()
        time?.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).orEmpty()
    }
    val duration=row.optDouble("seconds",0.0).toLong().coerceAtLeast(0)
    val clock=if(duration>=3600)java.lang.String.format("%d:%02d:%02d",duration/3600,duration/60%60,duration%60)
        else java.lang.String.format("%02d:%02d",duration/60,duration%60)
    val size=android.text.format.Formatter.formatShortFileSize(context,row.optLong("bytes"))
    ListItem(headlineContent={ Text(row.optString("title")) },
        leadingContent={ Icon(painterResource(R.drawable.settings_video),null,Modifier.size(22.dp)) },
        supportingContent={ Text(listOf(prefs.tr(if (unavailable) "无法读取录制文件" else status),started,"$clock · $size").filter(String::isNotEmpty).joinToString("\n")) },
        trailingContent={
            if (active) TextButton(enabled=row.optString("status")!="stopping",onClick={ LiveCaptureService.stop(context,row.getString("source"),row.getString("work")) }) { Text(prefs.tr("停止录制")) }
            else if (!unavailable) IconButton(onClick={ deleting = true }) { Icon(painterResource(R.drawable.delete_action),prefs.tr("删除录制")) }
        }, modifier=Modifier.clickable(enabled=!active && !unavailable && parts != null && parts.length()>0) {
            if(requireNotNull(parts).length()==1)play(id,parts.getInt(0)) else choosing=true
        })
    HorizontalDivider()
    if(parts!=null && choosing)AlertDialog(onDismissRequest={choosing=false},title={Text(prefs.tr("录制分卷"))},
        text={LazyColumn { items(parts.length()) { i->
            val number=parts.getInt(i)
            TextButton(onClick={choosing=false;play(id,number)}) { Text((number+1).toString()) }
        } }},confirmButton={},dismissButton={TextButton(onClick={choosing=false}){Text(prefs.tr("取消"))}})
    if (parts != null && showSingleVolume) for (i in 0 until parts.length()) {
        val number=parts.getInt(i)
        TextButton(onClick={play(id,number)}) { Text(prefs.tr("录制分卷")+" "+(number+1)) }
    }
    if (failed) Failure("无法读取录制文件",prefs::tr) { deleting=true }
    if (deleting) AlertDialog(onDismissRequest={deleting=false},title={Text(prefs.tr("删除录制"))},
        text={Text(row.optString("title")+"\n"+prefs.tr("删除这次录制及其全部文件？"))},
        dismissButton={TextButton(onClick={deleting=false}){Text(prefs.tr("取消"))}},
        confirmButton={TextButton(onClick={
            deleting=false; scope.launch {
                try { withContext(Dispatchers.IO) { store.deleteRecording(id) }; failed=false; refresh() }
                catch(e:CancellationException){throw e} catch(_:Exception){failed=true}
            }
        }) { Text(prefs.tr("删除")) }})
}
