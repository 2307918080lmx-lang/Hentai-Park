package com.hentaipark.hentai_park

import org.json.JSONObject
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.util.UUID
import kotlinx.coroutines.*
import uniffi.park_ffi.*

internal data class VoiceTrack(val id:String,val name:String,val kind:String,val captions:List<String>)
internal data class VoiceSibling(val id:String,val name:String,val kind:String,val links:List<String>)
internal fun voiceTracks(siblings:List<VoiceSibling>):List<VoiceTrack>{
    fun stem(name:String,ext:Set<String>):String? {
        val dot=name.lastIndexOf('.')
        if('/' in name || '\\' in name || dot<1 || name.substring(dot+1).lowercase() !in ext)return null
        return name.substring(0,dot).lowercase()
    }
    val captions=siblings.filter{it.kind=="subtitle"}
    val ids=captions.mapTo(HashSet()){it.id}
    val stems=captions.groupBy{stem(it.name,setOf("lrc","vtt","srt"))}
    val extensions=setOf("mp3","flac","wav","m4a","aac","ogg","opus","mp4","m4v","mkv","webm","m3u8")
    return siblings.filter{it.kind=="audio" || it.kind=="video"}.map{node->
        val matched=stem(node.name,extensions)?.let{stems[it]}.orEmpty()
        VoiceTrack(node.id,node.name,node.kind,(node.links.filter{it in ids}+matched.map{it.id}).distinct())
    }
}
private fun clockLabel(ms:Long):String {
    val seconds=ms.coerceAtLeast(0)/1000
    return "%d:%02d".format(seconds/60,seconds%60)
}

// 原生解析按开始时间稳定排序。跳过尚未开始的字幕，重叠时仍取最后一条有效字幕。
internal fun voiceCueAt(cues: List<VoiceCue>, position: Long): Int {
    var low = 0
    var high = cues.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (cues[mid].startMs <= position) low = mid + 1 else high = mid
    }
    for (i in low - 1 downTo 0) {
        if ((cues[i].endMs ?: Long.MAX_VALUE) > position) return i
    }
    return -1
}

@Composable
private fun VoiceTimeline(position: LongState, prefix: Long, total: Long?, ready: Boolean, seek: (Long) -> Unit) {
    val elapsed = prefix + position.longValue
    val label = remember(elapsed / 1000, total) {
        clockLabel(elapsed) + " / " + (total?.let(::clockLabel) ?: "—")
    }
    Text(label)
    if (total == null || total <= 0) return
    var drag by remember(total) { mutableStateOf<Float?>(null) }
    Slider(value=drag ?: (elapsed.toFloat()/total).coerceIn(0f,1f),onValueChange={drag=it},enabled=ready,
        onValueChangeFinished={
            val dest=((drag ?: 0f)*total).toLong().coerceIn(0,total)
            drag=null
            seek(dest)
        })
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VoicePlayer(store:ProgressStore,prefs:ReaderPreferences,source:String,work:String,title:String,
                         tracks:List<VoiceTrack>,start:String,offline:ChapterKey?,back:()->Unit,detail:JSONObject?=null){
    if(tracks.isEmpty())return
    val context=LocalContext.current.applicationContext
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val scope=rememberCoroutineScope()
    var index by rememberSaveable { mutableIntStateOf(tracks.indexOfFirst{it.id==start}.coerceAtLeast(0)) }
    val track=tracks[index]
    var wanted by rememberSaveable { mutableStateOf(true) }
    var joined by rememberSaveable { mutableStateOf(false) }
    val durations=remember { mutableStateMapOf<String,Long>() }
    var requestPosition by remember { mutableStateOf<Long?>(null) }
    val clock=remember(track.id){mutableLongStateOf(0)}
    var position by clock
    var ready by remember(track.id){mutableStateOf(false)}
    var failed by remember(track.id){mutableStateOf(false)}
    var original by remember(track.id){mutableStateOf<PlaybackConfirmation?>(null)}
    DisposableEffect(original) {
        val ticket = original
        onDispose { ticket?.session?.close() }
    }
    var problem by remember(track.id){mutableStateOf<SourceFailure?>(null)}
    var playing by remember(track.id){mutableStateOf(false)}
    var retry by remember{mutableIntStateOf(0)}
    var player by remember{mutableStateOf<ExoPlayer?>(null)}
    var list by rememberSaveable{mutableStateOf(false)}
    var settings by rememberSaveable{mutableStateOf(false)}
    var backgroundReady by remember{mutableStateOf(false)}
    var backgroundError by remember{mutableStateOf(false)}
    var backgroundLocked by remember{mutableStateOf(false)}
    val lease=remember {UUID.randomUUID().toString()}
    fun select(i:Int,offset:Long){
        if(i !in tracks.indices)return
        if(i==index){player?.seekTo(offset);position=offset}
        else{requestPosition=offset;index=i}
    }
    val currentSelect by rememberUpdatedState(::select)
    val currentBack by rememberUpdatedState(back)
    DisposableEffect(context,lease,prefs.voiceBackground,backgroundLocked){
        var active=true
        backgroundReady=false;backgroundError=false
        if(prefs.voiceBackground && !backgroundLocked)VoicePlaybackService.start(context,lease,prefs.tr("后台播放"),prefs.tr("播放"),prefs.tr("暂停"),{started->
            if(active){backgroundReady=started;backgroundError=!started}
        }){ action->if(active)when(action){"pause"->wanted=false;"play"->wanted=true;"stop"->{wanted=false;currentBack()}} }
        onDispose{active=false;VoicePlaybackService.stop(context,lease)}
    }
    DisposableEffect(lifecycle,prefs.locked,prefs.timeout) {
        var timer:Job?=null
        val observer=LifecycleEventObserver{_,event->
            if(event==Lifecycle.Event.ON_STOP) {
                if(!backgroundReady)wanted=false
                if(prefs.locked)timer=scope.launch{delay(prefs.timeout);wanted=false;backgroundLocked=true}
            }else if(event==Lifecycle.Event.ON_START){timer?.cancel();backgroundLocked=false}
        }
        lifecycle.addObserver(observer)
        onDispose{timer?.cancel();lifecycle.removeObserver(observer)}
    }
    LaunchedEffect(lease,backgroundReady,ready,playing,list){
        if(backgroundReady)VoicePlaybackService.setPlaying(lease,playing && !list,ready && !list)
    }
    val currentWanted by rememberUpdatedState(wanted)
    LaunchedEffect(player,wanted,ready,list){if(ready)player?.playWhenReady=wanted && !list}
    LaunchedEffect(track.id,retry){
        val writer=PositionWriter(context,ChapterKey(source,work,track.id),track.name,prefs.incognito,offline)
        val request=Request()
        val cancel=launch(start=CoroutineStart.UNDISPATCHED){try{awaitCancellation()}finally{request.cancel()}}
        var route:PlaybackSession?=null
        var engine:ExoPlayer?=null
        var started=false
        try{
            original=null;problem=null;failed=false;ready=false;playing=false
            val saved=writer.resume()
            val offset=requestPosition ?: saved
            requestPosition=null
            val local=if(offline==null)null else withContext(Dispatchers.IO){store.bundleFile(offline,track.id)}
            val address=if(local!=null)null else withContext(Dispatchers.IO){
                AndroidSources.get(context,prefs.proxy).videoLines(source,work,track.id,request).use{lines->
                    val options=lines.options();require(options.isNotEmpty())
                    route=lines.play(options.indexOfFirst{it.preferred}.coerceAtLeast(0),request)
                    requireNotNull(route).localUrl()
                }
            }
            val p=createParkPlayer(context)
            engine=p;player=p
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),true)
            p.addListener(object:Player.Listener{
                override fun onIsPlayingChanged(isPlaying:Boolean){playing=isPlaying}
                override fun onPlayerError(error:PlaybackException){
                    if(started) requestPosition=p.currentPosition.coerceAtLeast(0)
                    problem=streamFailure(route);failed=true;ready=false
                }
                override fun onPlayWhenReadyChanged(playWhenReady:Boolean,reason:Int){
                    if(reason==Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS || reason==Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)wanted=playWhenReady
                }
                override fun onPlaybackStateChanged(state:Int){
                    if(state==Player.STATE_READY){started=true;ready=true;if(p.duration>0)durations[track.id]=p.duration}
                    if(state==Player.STATE_ENDED && currentWanted){
                        if(index+1<tracks.size)currentSelect(index+1,0) else wanted=false
                    }
                }
            })
            if(local!=null)p.setMediaSource(offlineMediaSource(context,local),offset) else p.setMediaItem(MediaItem.fromUri(requireNotNull(address)),offset)
            p.prepare();p.playWhenReady=currentWanted && !list
            while(true){
                if(started){
                    position=p.currentPosition.coerceAtLeast(0)
                    if(p.duration>0)durations[track.id]=p.duration
                    writer.save(position/1000,durations[track.id]?.div(1000))
                }
                delay(300)
            }
        }catch(e:CancellationException){throw e}
        catch(e:Exception){
            if(e is SourceFailure.ConfirmationRequired) original=request.takePlaybackConfirmation()
            problem=e as? SourceFailure
            failed=true
        }
        finally{
            request.cancel()
            engine?.let{p->
                if(started)writer.save(p.currentPosition.coerceAtLeast(0)/1000,durations[track.id]?.div(1000))
                p.release()
                if(player===p)player=null
            }
            writer.close()
            withContext(NonCancellable+Dispatchers.IO){cancel.cancelAndJoin();route?.revoke();route?.close();request.close()}
        }
    }
    var cues by remember(track.id){mutableStateOf(emptyList<VoiceCue>())}
    val captions=remember{mutableStateMapOf<String,List<VoiceCue>>()}
    var caption by rememberSaveable(track.id){ mutableIntStateOf(0) }
    var captionError by remember(track.id){mutableStateOf(false)}
    var captionRetry by remember{mutableIntStateOf(0)}
    LaunchedEffect(track.id,caption,captionRetry){
        cues=emptyList();captionError=false
        val id=track.captions.getOrNull(caption) ?: return@LaunchedEffect
        try{cues=captions[id] ?: (if(offline!=null)withContext(Dispatchers.IO){store.offlineSubtitles(offline,id)}
            else sourceCall(context,prefs.proxy){s,r->s.voiceSubtitles(source,work,id,r)}).also{captions[id]=it}}
        catch(e:CancellationException){throw e}catch(_:Exception){captionError=true}
    }
    BackHandler{if(list)list=false else back()}
    var details by rememberSaveable(source,work){mutableStateOf(false)}
    if(details) {
        val stored by produceState<JSONObject?>(detail,source,work,detail){
            if(value==null) value=withContext(Dispatchers.IO){runCatching { store.storedWork(source,work)?.let(::JSONObject) }.getOrNull()}
        }
        AlertDialog(onDismissRequest={details=false},title={Text(prefs.tr("作品详情"))},text={
            LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                item {Text(title,style=MaterialTheme.typography.titleMedium)}
                item {Text(track.name)}
                if(offline!=null) item {Text(prefs.tr("离线播放"))}
                stored?.let { data ->
                    for(field in listOf("authors","tags")) {
                        val values=data.optJSONArray(field).strings()
                        if(values.isNotEmpty()) item {Text(values.joinToString(" · "))}
                    }
                    for(field in listOf("uploaded","description")) {
                        val text=data.optString(field)
                        if(text.isNotBlank()) item {androidx.compose.foundation.text.selection.SelectionContainer{Text(text)}}
                    }
                }
            }
        },confirmButton={TextButton(onClick={details=false}){Text(prefs.tr("关闭"))}})
    }
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal=16.dp)){
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            ParkBarTitle(title)
            IconButton(onClick={list=!list}){Icon(painterResource(R.drawable.list_action),prefs.tr("选集"))}
            IconButton(onClick={details=true}){Icon(painterResource(R.drawable.settings_info),prefs.tr("作品详情"))}
            IconButton(onClick={settings=!settings}){Icon(painterResource(R.drawable.tune),prefs.tr("播放设置"))}
        }
        Text(track.name,style=MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if(list){
            LazyColumn{itemsIndexed(tracks){i,t->TextButton(onClick={select(i,0);list=false}){Text(t.name)}}}
            return@Column
        }
        if(settings){
            Row{Checkbox(joined,{joined=it});Text(prefs.tr("合并曲目时间轴与字幕"))}
            Row{Checkbox(prefs.voiceBackground,{enabled->scope.launch{
                try{prefs.setVoiceBackgroundPlayback(enabled)}catch(e:CancellationException){throw e}catch(_:Exception){backgroundError=true}
            }});Text(prefs.tr("后台播放"))}
            if(track.captions.size>1)track.captions.forEachIndexed{i,id->TextButton(onClick={caption=i}){Text(id)}}
        }
        if(backgroundError)Text(prefs.tr("后台播放不可用"))
        if(failed){SourceRetry(source,prefs,problem,"媒体播放失败",original){retry++};return@Column}
        if(track.kind=="video")AndroidView(factory={PlayerView(it).apply{useController=false}},update={it.player=player},
            modifier=Modifier.fillMaxWidth().aspectRatio(16f/9f))
        val combined=joined && tracks.all{durations[it.id]!=null}
        val prefix=if(combined)(0 until index).sumOf{durations.getValue(tracks[it].id)} else 0L
        val total=if(combined)tracks.sumOf{durations.getValue(it.id)} else durations[track.id]
        Row(Modifier.fillMaxWidth().padding(vertical=8.dp),horizontalArrangement=Arrangement.Center) {
            IconButton(enabled=index>0,onClick={select(index-1,0)}){
                Icon(painterResource(androidx.media3.ui.R.drawable.exo_icon_previous),prefs.tr("上一集"))
            }
            FilledIconButton(enabled=ready,onClick={if(!wanted && player?.playbackState==Player.STATE_ENDED)player?.seekTo(0);wanted=!wanted}){
                Icon(painterResource(if(wanted)androidx.media3.ui.R.drawable.exo_icon_pause else androidx.media3.ui.R.drawable.exo_icon_play),prefs.tr(if(wanted)"暂停" else "播放"))
            }
            IconButton(enabled=index<tracks.lastIndex,onClick={select(index+1,0)}){
                Icon(painterResource(androidx.media3.ui.R.drawable.exo_icon_next),prefs.tr("下一集"))
            }
        }
        key(track.id) {
            VoiceTimeline(clock,prefix,total,ready) { target ->
                var dest=target
                if(combined){
                    var i=0
                    while(i<tracks.lastIndex && dest>=durations.getValue(tracks[i].id)){dest-=durations.getValue(tracks[i].id);i++}
                    select(i,dest)
                }else select(index,dest)
            }
        }
        if(captionError)Failure("加载失败",prefs::tr){captionRetry++}
        else {
            val currentCue by remember(track.id){derivedStateOf{voiceCueAt(cues,position)}}
            val scroll=androidx.compose.foundation.lazy.rememberLazyListState()
            val sections=if(joined)tracks.indices else index..index
            fun lines(t:VoiceTrack)=if(t.id==track.id)cues else captions[t.captions.firstOrNull()].orEmpty()
            val startRow=if(joined)(0 until index).sumOf{1+lines(tracks[it]).size}+1 else 0
            LaunchedEffect(startRow,currentCue){if(currentCue>=0)scroll.animateScrollToItem(startRow+currentCue)}
            LazyColumn(state=scroll){
                for(i in sections){
                    val t=tracks[i]
                    if(joined)item{TextButton(onClick={select(i,0)}){Text(t.name)}}
                    itemsIndexed(lines(t)){n,cue->
                        TextButton(onClick={select(i,cue.startMs)}){ Text(cue.text,color=if(i==index && n==currentCue)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface) }
                    }
                }
            }
        }
    }
}
