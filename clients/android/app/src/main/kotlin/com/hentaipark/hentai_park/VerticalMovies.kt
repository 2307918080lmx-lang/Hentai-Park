package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import uniffi.park_ffi.*

internal data class MovieClip(val work:String,val episode:String,val title:String,val item:JSONObject,
                             val attachment:JSONObject?=null,val videoIndex:Int?=null) {
    val identity get() = work to (videoIndex?.let { "postVideo:$it" } ?: episode)
}

internal fun postClips(rows: List<JSONObject>): List<MovieClip> = rows.flatMap { post ->
    val id=post.optString("id")
    val media = post.optJSONArray("media") ?: return@flatMap emptyList()
    var videoCount = 0
    if (id.isBlank()) emptyList() else (0 until media.length()).mapNotNull { index ->
        val attachment = media.optJSONObject(index) ?: return@mapNotNull null
        if (attachment.optString("type") != "video") return@mapNotNull null
        val videoIndex = post.optInt("postVideoIndex",videoCount++)
        val mediaIndex = post.optInt("postVideoMediaIndex",index)
        val episode=(attachment.opt("episodeId") as? String)?.takeIf { it.isNotBlank() }
        val url=attachment.opt("url") as? String
        if (episode==null && url.isNullOrBlank() && attachment.optJSONObject("resource")==null) return@mapNotNull null
        MovieClip(id,episode ?: "media:$mediaIndex",post.optString("title").ifBlank { post.optString("text") },
            post,attachment,videoIndex)
    }
}

@Composable
internal fun PostVideoSequence(store:ProgressStore,prefs:ReaderPreferences,source:String,initialRows:List<JSONObject>,
                              initialPage:Int,initialCursor:String?,initialMore:Boolean,post:Boolean,initialItem:JSONObject?,
                              requiresCursor:Boolean=false,
                              blocked:(JSONObject)->String?,load:suspend (Int,String?)->JSONObject,back:()->Unit) {
    var rows by remember { mutableStateOf((initialRows+listOfNotNull(initialItem)).distinctBy { it.optString("id") }) }
    var page by remember { mutableIntStateOf(initialPage) }
    var cursor by remember { mutableStateOf(initialCursor) }
    var more by remember { mutableStateOf(initialMore) }
    var generation by remember { mutableIntStateOf(0) }
    var request by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var gaps by remember { mutableIntStateOf(0) }
    var reveal by rememberSaveable { mutableStateOf(false) }
    var accepted by rememberSaveable { mutableStateOf(false) }
    var checkInitial by rememberSaveable { mutableStateOf(initialItem!=null && blocked(initialItem)!=null) }
    val visited=remember(generation) { mutableSetOf<String>().apply { if (page>0) cursor?.let(::add) } }
    val clips=remember(rows,reveal,accepted,prefs.filterJson) {
        val allowed=rows.filter { row -> reveal || blocked(row)==null || accepted && row.optString("id")==initialItem?.optString("id") }
        if(post) postClips(allowed).distinctBy { it.identity }
        else allowed.map { row ->
            val item=JSONObject(row.toString()).put("mediaKind","video").put("contentDomain","shortvideo")
            MovieClip(item.getString("id"),"_",item.optString("title"),item)
        }
    }
    var focusWork by rememberSaveable { mutableStateOf(initialItem?.optString("id")) }
    var focusPart by rememberSaveable { mutableStateOf<String?>(null) }
    fun next() { if (!busy && more && error==null && gaps<3) { busy=true;request++ } }
    fun refresh() {
        generation++;page=0;cursor=null;more=true;error=null;gaps=0;rows=emptyList()
        focusWork=null;focusPart=null;accepted=false;busy=true;request++
    }
    fun toggle() { reveal=!reveal;gaps=0 }
    LaunchedEffect(request) {
        if(request==0) return@LaunchedEffect
        val epoch=generation
        try {
            val result=load(page+1,cursor)
            if(epoch!=generation) return@LaunchedEffect
            val fresh=result.optJSONArray("items").objects()+result.optJSONArray("sections").objects().flatMap { it.optJSONArray("items").objects() }
            val seen=rows.mapTo(mutableSetOf()) {it.optString("id")}
            val unique=fresh.filter { it.optString("id").isNotBlank() && seen.add(it.getString("id")) }
            val matched=unique.filter {reveal || blocked(it)==null}
            gaps=if(if(post) postClips(matched).isEmpty() else matched.isEmpty()) gaps+1 else 0
            rows=rows+unique
            val token=result.optString("cursor").takeUnless { result.isNull("cursor") || it.isBlank() }
            val hasNext=result.optBoolean("hasNext")
            more=hasNext && (if(token==null) !requiresCursor else visited.add(token))
            if(hasNext && !more) error=prefs.tr("分页链接无效")
            cursor=token;page++
        } catch(e:CancellationException){throw e}
        catch(e:Exception){if (epoch==generation) error=sourceMessage(e)}
        finally { if(epoch==generation) busy=false }
    }
    val activeIndex=clips.indexOfFirst { it.work==focusWork && (focusPart==null || it.identity.second==focusPart) }
    var restoringFocus by remember { mutableStateOf(focusWork!=null && activeIndex<0) }
    val findingFocus=restoringFocus && activeIndex<0 && (more || error!=null)
    LaunchedEffect(activeIndex,more,error,gaps) {
        if (activeIndex>=0 || !more && error==null || gaps>=3) restoringFocus=false
    }
    val nearEnd=clips.isEmpty() || findingFocus || activeIndex>=clips.size-maxOf(3,prefs.shortPreload+1)
    LaunchedEffect(page,busy,checkInitial,nearEnd) {
        if (!checkInitial && nearEnd) next()
    }
    if(checkInitial && initialItem!=null) {
        val dismiss={checkInitial=false}
        AlertDialog(onDismissRequest=dismiss,title={Text(prefs.tr("内容已屏蔽"))},text={
            Text(prefs.tr("包含已屏蔽的内容：{tags}",mapOf("tags" to blocked(initialItem).orEmpty())))
        },confirmButton={TextButton(onClick={accepted=true;checkInitial=false}){Text(prefs.tr("继续"))}},
            dismissButton={TextButton(onClick=dismiss){Text(prefs.tr("取消"))}})
        return
    }
    val action=if(error!=null) "重试" else if(more && !busy && gaps>=3) "加载更多" else null
    val advance={if(error!=null && !more) refresh() else { error=null;gaps=0;next() }}
    val toggleLabel=if(reveal) "隐藏已屏蔽内容" else "显示已屏蔽内容"
    if(clips.isEmpty() || findingFocus) {
        AlertDialog(onDismissRequest=back,title={Text(prefs.tr("短视频模式"))},text={Column {
            if(busy) CircularProgressIndicator() else Text(error?.let(prefs::tr) ?: prefs.tr("暂无内容"))
            if(action!=null) TextButton(onClick=advance){Text(prefs.tr(action))}
            TextButton(enabled=!busy,onClick=::refresh){Text(prefs.tr("刷新"))}
            TextButton(onClick=::toggle){Text(prefs.tr(toggleLabel))}
        }},confirmButton={TextButton(onClick=back){Text(prefs.tr("返回"))}})
    } else key(generation,reveal) {
        VerticalMovies(store,source,clips,activeIndex.coerceAtLeast(0),false,prefs,::next,back,action,advance,
            focused={ focusWork=it.work;focusPart=it.identity.second },refresh=::refresh,toggle=::toggle,toggleLabel=toggleLabel,
            restoreByIdentity=true)
    }
}

private class ClipSlot {
    var player by mutableStateOf<ExoPlayer?>(null)
    var ready by mutableStateOf(false)
    var playing by mutableStateOf(false)
    var ended by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var original by mutableStateOf<PlaybackConfirmation?>(null)
    var problem by mutableStateOf<SourceFailure?>(null)
    var retry:()->Unit = {}
    var writer:PositionWriter? = null
    var visited = false
    fun save() {
        val p=player ?: return
        if(visited && ready) writer?.save(p.currentPosition.coerceAtLeast(0)/1000,p.duration.takeIf { it>0 }?.div(1000))
    }
}

private suspend fun prepareClip(context:Context,source:String,clip:MovieClip,prefs:ReaderPreferences,slot:ClipSlot,preparing:Semaphore?,loop:Boolean) = coroutineScope {
    val request=Request()
    val cancel=launch(start=CoroutineStart.UNDISPATCHED){try{awaitCancellation()}finally{request.cancel()}}
    var route:PlaybackSession?=null
    var post:PostVideo?=null
    val writer=PositionWriter(context,ChapterKey(source,clip.work,clip.episode),clip.title,prefs.incognito)
    var player:ExoPlayer?=null
    try {
        suspend fun open() {
            val resume=writer.resume()
            val address=withContext(Dispatchers.IO){
                val service=AndroidSources.get(context,prefs.proxy)
                if (clip.attachment != null) {
                    service.openPostVideo(source,clip.work,clip.episode,clip.attachment.toString(),request)
                        .also { post=it }.location()
                } else service.videoLines(source,clip.work,clip.episode,request).use { lines ->
                    val choices=lines.options()
                    require(choices.isNotEmpty())
                    route=lines.play(choices.indexOfFirst{it.preferred}.coerceAtLeast(0),request)
                    requireNotNull(route).localUrl()
                }
            }
            val p=createParkPlayer(context)
            player=p
            if(loop)p.repeatMode=Player.REPEAT_MODE_ONE
            slot.writer=writer
            p.addListener(object:Player.Listener {
                override fun onIsPlayingChanged(isPlaying:Boolean){slot.playing=isPlaying}
                override fun onPlaybackStateChanged(state:Int){
                    if(state==Player.STATE_READY)slot.ready=true
                    slot.ended=state==Player.STATE_ENDED
                    if(state==Player.STATE_ENDED)slot.save()
                }
                override fun onPlayerError(error:PlaybackException){slot.problem=streamFailure(route);slot.failed=true}
            })
            p.setMediaItem(MediaItem.fromUri(address),resume)
            p.prepare()
            slot.player=p
            snapshotFlow {slot.ready || slot.failed}.first { it }
        }
        if(preparing==null)open() else preparing.withPermit {open()}
        awaitCancellation()
    } catch(e:CancellationException){throw e}
    catch(e:Exception){
        if(e is SourceFailure.ConfirmationRequired) slot.original=request.takePlaybackConfirmation()
        slot.problem=e as? SourceFailure
        slot.failed=true
    }
    finally {
        request.cancel()
        slot.save()
        slot.writer=null
        slot.player=null
        player?.release()
        writer.close()
        withContext(NonCancellable+Dispatchers.IO){cancel.cancelAndJoin();route?.revoke();route?.close();post?.close();request.close()}
    }
}

// 播放时钟和拖动位置只更新进度条。播放窗口只需要知道是否正在拖动。
@Composable
private fun ClipTimeline(slot: ClipSlot, player: ExoPlayer, duration: Long, foreground: Boolean,
                         scrubbing: MutableState<Float?>) {
    var fraction by remember(player) { mutableFloatStateOf(0f) }
    LaunchedEffect(player,duration,foreground,slot.playing) {
        if (!foreground) return@LaunchedEffect
        do {
            fraction=(player.currentPosition.toFloat()/duration).coerceIn(0f,1f)
            if (!slot.playing) break
            delay(250)
        } while (true)
    }
    Slider(value=scrubbing.value ?: fraction,onValueChange={scrubbing.value=it},onValueChangeFinished={
        scrubbing.value?.let { value ->
            fraction=value
            player.seekTo((value*duration).toLong().coerceIn(0L,duration))
            slot.save()
        }
        scrubbing.value=null
    })
    DisposableEffect(player,scrubbing) { onDispose { scrubbing.value=null } }
}

@Composable
internal fun VerticalMovies(store:ProgressStore, source:String, clips:List<MovieClip>, initial:Int, drama:Boolean,
                           prefs:ReaderPreferences, more:()->Unit, back:()->Unit, pageAction:String?=null, pageClicked:()->Unit=more,focused:(MovieClip)->Unit={},refresh:(()->Unit)?=null,
                           toggle:(()->Unit)?=null,toggleLabel:String="",restoreByIdentity:Boolean=false) {
    if(clips.isEmpty()) return
    val context=LocalContext.current.applicationContext
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var foreground by remember {mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))}
    DisposableEffect(lifecycle){
        val observer=LifecycleEventObserver{_,_->foreground=lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)}
        lifecycle.addObserver(observer)
        onDispose {lifecycle.removeObserver(observer)}
    }
    val feed by rememberUpdatedState(clips)
    val pager=rememberPagerState(initialPage=initial.coerceIn(clips.indices)){feed.size}
    val target=initial.coerceIn(clips.indices)
    var focusReady by remember { mutableStateOf(!restoreByIdentity || pager.settledPage==target) }
    LaunchedEffect(pager) {
        if (!focusReady) {
            pager.scrollToPage(target)
            focusReady=true
        }
    }
    if (!focusReady) return
    val current=clips[pager.settledPage.coerceIn(clips.indices)]
    val slots=remember { mutableStateMapOf<Pair<String,String>,ClipSlot>() }
    val recent=remember { mutableStateListOf<Pair<String,String>>() }
    val active=slots[current.identity]
    val keep=if(drama)2 else prefs.shortRetain
    val ahead=if(drama)1 else prefs.shortPreload
    val permits=remember(ahead,keep){Semaphore(if(drama)3 else 1+ahead+keep)}
    val preparing=remember { Semaphore(2) }
    val prior=recent.filter { it!=current.identity }.take(keep)
    var wantsPlay by rememberSaveable {mutableStateOf(true)}
    val scrubbing = remember(current.identity) { mutableStateOf<Float?>(null) }
    val dragging by remember(scrubbing) { derivedStateOf { scrubbing.value != null } }
    val playbackVisible = foreground && !pager.isScrollInProgress && !dragging
    var expanded by rememberSaveable(current.identity) { mutableStateOf(false) }
    var clean by rememberSaveable {mutableStateOf(false)}
    var favorite by remember(current.identity){mutableStateOf(false)}
    var writeFailed by remember(current.identity){mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val fetchMore by rememberUpdatedState(more)
    LaunchedEffect(current.identity,clips.size){
        if(pager.settledPage>=clips.size-maxOf(3,ahead+1))fetchMore()
    }
    LaunchedEffect(current.identity){
        focused(current)
        recent.remove(current.identity);recent.add(0,current.identity)
        while(recent.size>1+keep)recent.removeAt(recent.lastIndex)
        try{favorite=withContext(Dispatchers.IO){if(prefs.incognito)store.isFavorite(source,current.work)
            else store.saveWorkSummary(source,current.item.toString(),null)}}
        catch(e:CancellationException){throw e}catch(_:Exception){writeFailed=true}
    }
    // 只有连续稳定播放两秒才释放旧集。暂停、缓冲、退后台或重新选集都会取消倒计时。
    LaunchedEffect(current.identity,active?.playing,foreground,wantsPlay){
        if(drama && foreground && wantsPlay && active?.playing==true){
            delay(2000);recent.removeAll{it!=current.identity}
        }
    }
    LaunchedEffect(current.identity,active?.ended,foreground,wantsPlay) {
        if(drama && foreground && wantsPlay && active?.ended==true) {
            if(pager.settledPage<clips.lastIndex)pager.animateScrollToPage(pager.settledPage+1)
            else wantsPlay=false
        }
    }
    val desired=buildList {
        add(current)
        for(id in prior) clips.find{it.identity==id}?.let{add(it)}
        if((!drama || prior.isEmpty()) && active?.ready==true && foreground)
            addAll(clips.drop(pager.settledPage+1).take(ahead))
    }.distinctBy{it.identity}
    for(clip in desired) key(clip.identity){
        var attempt by remember {mutableIntStateOf(0)}
        val slot=remember(attempt){ClipSlot()}
        DisposableEffect(slot){slot.retry={attempt++};slots[clip.identity]=slot;onDispose{slot.original?.session?.close();if(slots[clip.identity]===slot)slots.remove(clip.identity)}}
        // 许可从发起解析一直持有到播放器与媒体路由全部释放；取消中的实例也计入额度。
        LaunchedEffect(slot){permits.withPermit {
            prepareClip(context,source,clip,prefs,slot,preparing.takeUnless {clip.identity==current.identity},!drama)
        }}
        val selected=clip.identity==current.identity
        DisposableEffect(selected,slot.player,playbackVisible,wantsPlay){
            val p=slot.player
            if(selected){slot.visited=true;p?.playWhenReady=playbackVisible && wantsPlay}
            else p?.pause()
            onDispose {if(selected && slot.player===p){p?.pause();slot.save()}}
        }
        LaunchedEffect(selected,foreground,slot.playing){if(selected && foreground && slot.playing)while(true){delay(5000);slot.save()}}
    }
    Dialog(onDismissRequest=back,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)){
        val dialogView=androidx.compose.ui.platform.LocalView.current
        if (!drama) DisposableEffect(dialogView,lifecycle) {
            val window=(dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
            fun showBars() {
                if (window != null) androidx.core.view.WindowCompat.getInsetsController(window,dialogView)
                    .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            }
            val observer=LifecycleEventObserver { _,event -> if (event == Lifecycle.Event.ON_RESUME) showBars() }
            lifecycle.addObserver(observer)
            showBars()
            onDispose { lifecycle.removeObserver(observer) }
        }
        DisposableEffect(dialogView,playbackVisible) {
            val previous=dialogView.keepScreenOn
            dialogView.keepScreenOn=playbackVisible
            onDispose { dialogView.keepScreenOn=previous }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)){
            VerticalPager(pager,Modifier.fillMaxSize()){index->
                val clip=feed[index]
                val player=slots[clip.identity]?.player
                Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
                    if(player!=null)AndroidView(factory={PlayerView(it).apply {useController=false}},update={it.player=player},
                        onRelease={it.player=null},modifier=Modifier.fillMaxSize())
                    if(index==pager.settledPage && active?.ready!=true && active?.failed!=true)CircularProgressIndicator()
                    Box(Modifier.fillMaxSize().clickable { clean=!clean })
                }
            }
            if(active?.failed==true) Surface(modifier=Modifier.align(Alignment.Center)){
                key(current.identity) {
                    SourceRetry(source,prefs,active.problem,"媒体播放失败",active.original){
                        if(current.attachment!=null && refresh!=null) refresh() else active.retry()
                    }
                }
            }
            if(!clean) {
                TextButton(onClick=back,modifier=Modifier.align(Alignment.TopStart).systemBarsPadding()){Text(prefs.tr("返回"),color=Color.White)}
                if(refresh!=null && toggle!=null) Box(Modifier.align(Alignment.TopEnd).systemBarsPadding()) {
                    var menu by remember { mutableStateOf(false) }
                    TextButton(onClick={menu=true}) {Text(prefs.tr("更多"),color=Color.White)}
                    DropdownMenu(menu,{menu=false}) {
                        DropdownMenuItem(text={Text(prefs.tr("刷新"))},onClick={menu=false;refresh()})
                        DropdownMenuItem(text={Text(prefs.tr(toggleLabel))},onClick={menu=false;toggle()})
                    }
                }
                Column(Modifier.align(Alignment.BottomStart).systemBarsPadding().padding(12.dp).background(Color.Black.copy(alpha=.7f)).padding(8.dp)){
                    val subtitle=current.item.optString("subtitle")
                    Column(Modifier.heightIn(max=180.dp).verticalScroll(rememberScrollState())) {
                        Text(current.title,color=Color.White,maxLines=if (expanded || drama) Int.MAX_VALUE else 2,
                            overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        if (!drama && subtitle.isNotBlank()) Text(subtitle,color=Color.LightGray,
                            maxLines=if (expanded) Int.MAX_VALUE else 2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    if (!drama) {
                        TextButton(onClick={expanded=!expanded}) { Text(prefs.tr(if(expanded) "收起简介" else "展开简介"),color=Color.White) }
                        val player=active?.player
                        if (player!=null && active.ready && player.duration>0) {
                            ClipTimeline(active,player,player.duration,foreground,scrubbing)
                        }
                    }
                    if (pageAction != null) TextButton(onClick=pageClicked) { Text(prefs.tr(pageAction),color=Color.White) }
                    Row{
                        TextButton(onClick={
                            if(!wantsPlay && active?.ended==true)active.player?.seekTo(0)
                            wantsPlay=!wantsPlay
                        }){Text(prefs.tr(if(wantsPlay)"暂停" else "播放"),color=Color.White)}
                        TextButton(onClick={scope.launch {
                            try{favorite=withContext(Dispatchers.IO){store.saveWorkSummary(source,current.item.toString(),!favorite)};writeFailed=false}
                            catch(e:CancellationException){throw e}catch(_:Exception){writeFailed=true}
                        }}){Text(prefs.tr(if(favorite)"取消应用内收藏" else "应用内收藏"),color=Color.White)}
                    }
                    if(writeFailed)Text(prefs.tr("保存失败，请重试"),color=Color.White)
                }
            }
        }
    }
}
