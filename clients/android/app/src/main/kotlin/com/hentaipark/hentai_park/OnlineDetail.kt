package com.hentaipark.hentai_park

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected as semanticsSelected
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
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
import java.io.IOException
import kotlin.math.roundToInt

@Composable
internal fun OnlinePicture(images:SourceImages?,url:String,title:String,prefs:ReaderPreferences,cover:Boolean=false,sourceBlurred:Boolean=false,
                          modifier:Modifier=Modifier,expanded:Boolean=false,onZoom:(Boolean)->Unit={},onStep:(Int)->Unit={},thumb:JSONObject?=null,
                          origin:CoverOrigin?=null,failureContent:(@Composable ()->Unit)?=null) {
    val anchor = origin?.takeIf { cover && !prefs.blurCovers && !sourceBlurred && thumb == null && it.key.url == url }
    val memory = LocalDecodedCovers.current
    var attempt by remember(url){mutableIntStateOf(0)}
    var result by remember(images,url,thumb,origin?.row) {
        val visible = anchor?.transfer() ?: if (anchor != null && images != null) memory?.current(anchor, images) else null
        mutableStateOf(visible?.let { CoverLoad(it, true) })
    }
    var failed by remember(images,url,thumb){mutableStateOf(false)}
    if (result == null) LaunchedEffect(images,url,thumb,origin?.row,attempt){
        val loader=images ?: return@LaunchedEffect
        val request=Request()
        val watcher=launch(start=CoroutineStart.UNDISPATCHED){try{awaitCancellation()}finally{request.cancel()}}
        try {
            failed=false
            result=withContext(Dispatchers.IO){
                loader.load(url,request).use { asset ->
                    val path = asset.path()
                    fun decode() = readPreviewBitmap(path,thumb) ?: run {asset.invalidate();throw IOException()}
                    if (!cover) CoverLoad(decode(), false)
                    else withContext(coverDecodeDispatcher) {
                        if (memory != null && anchor?.row != null) memory.load(anchor.key, anchor.row, loader, path, ::decode)
                        else CoverLoad(decode(), false)
                    }
                }
            }
        } catch(e:CancellationException){throw e}
        catch(_:Exception){failed=true}
        finally {withContext(NonCancellable){watcher.cancelAndJoin();request.close()}}
    }
    val bitmap = result?.bitmap
    val position = anchor?.attach(bitmap) ?: Modifier
    Box(modifier.then(position),contentAlignment=androidx.compose.ui.Alignment.Center){
        when {
            failed && failureContent!=null -> failureContent()
            failed->TextButton(onClick={attempt++}){Text(prefs.tr("重试"))}
            bitmap==null->{
                val show by produceState(!cover, url, attempt) {
                    if (cover) { delay(150);value=true }
                }
                if (show) CircularProgressIndicator(Modifier.size(24.dp))
            }
            cover->{
                LoadedCover(bitmap, title, prefs, sourceBlurred, origin?.detail == true || result?.reused == true)
            }
            else->ArticleBitmap(bitmap,title,expanded,onZoom,onStep,8f)
        }
    }
}

@Composable
internal fun LoadedCover(bitmap: Bitmap, title: String, prefs: ReaderPreferences, sourceBlurred: Boolean, reused: Boolean) {
    val blur = when { prefs.blurCovers -> 14.dp; sourceBlurred -> 6.dp; else -> 0.dp }
    if (reused || !motionAllowed()) {
        CoverPicture(bitmap, title, blur)
    } else {
        val fade = remember(bitmap) { Animatable(0f) }
        LaunchedEffect(fade) { fade.animateTo(1f, tween(150)) }
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = fade.value }) {
            CoverPicture(bitmap, title, blur)
        }
    }
}

internal class OnlineDetailState {
    var detail by mutableStateOf<JSONObject?>(null)
    var summary by mutableStateOf<JSONObject?>(null)
    var related by mutableStateOf(DetailPageState())
}

internal class DetailPageState {
    var rows by mutableStateOf<List<JSONObject>?>(null)
    var loadedPage by mutableIntStateOf(0)
    var requestedPage by mutableIntStateOf(0)
    var retry by mutableIntStateOf(0)
    var cursor by mutableStateOf<String?>(null)
    var more by mutableStateOf(false)
    var failure by mutableStateOf<String?>(null)
}

@OptIn(ExperimentalLayoutApi::class,ExperimentalMaterial3Api::class)
@Composable
internal fun OnlineDetail(store:ProgressStore, source:String,id:String,preview:JSONObject?,metadata:Boolean,site:JSONObject,images:SourceImages?,prefs:ReaderPreferences,catalog:List<JSONObject>,initialEpisode:String?=null,metadataContext:JSONObject?=null,
                          state: OnlineDetailState = remember(source, id) { OnlineDetailState() },
                          openSite:()->Unit,openRelated:(JSONObject)->Unit) {
    if (!metadata && site.optString("type") == "tavern" && site.optJSONObject("capabilities")?.optBoolean("tavernAsset") == true) {
        key(source, id) { TavernSourceDetail(store, source, id, preview, images, prefs) }
        return
    }
    val context=LocalContext.current
    val siteReader = rememberSiteReader(prefs)
    val subscriptionRead = LocalSubscriptionRead.current
    val detail = state.detail
    val summary = if (detail == null) null else state.summary
    val coverOrigin = if (!metadata && initialEpisode == null && preview != null &&
        !preview.optBoolean("coverBlurred") && detail?.optBoolean("coverBlurred") != true &&
        site.optString("type") != "novel") rememberDetailCover(source, id, preview) else null
    var error by remember {mutableStateOf<String?>(null)}
    var attempt by remember {mutableIntStateOf(0)}
    var selected by rememberSaveable {mutableStateOf<Int?>(null)}
    var favorite by remember {mutableStateOf(false)}
    // 收藏按钮所在的列表项可能已经滚出屏幕，撤销后在页面级重新核对状态。
    val undoRevision = workUndoRevision()
    val initialRevision = remember(source, id) { undoRevision }
    LaunchedEffect(undoRevision) {
        if (undoRevision != initialRevision && !metadata && state.detail != null) {
            try {
                favorite = withContext(Dispatchers.IO) { store.isFavorite(source, id) }
            } catch (_: StorageException) {
                android.widget.Toast.makeText(context, prefs.tr("加载失败"), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    var watching by rememberSaveable {mutableStateOf(initialEpisode)}
    var previewPage by rememberSaveable(source,id) { mutableStateOf<Int?>(null) }
    var showExtras by rememberSaveable { mutableStateOf(false) }
    var commentsPage by rememberSaveable(source,id) { mutableStateOf(false) }
    var showBlocked by rememberSaveable { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    LaunchedEffect(source,id,attempt){
        error=null
        try {
            if (state.detail != null && attempt == 0) {
                if (!metadata) favorite = withContext(Dispatchers.IO) { store.isFavorite(source, id) }
                return@LaunchedEffect
            }
            val seed=preview ?: if(metadata) null else withContext(Dispatchers.IO){store.storedWork(source,id)?.let(::JSONObject)}
            val args=JSONArray().put(id)
            if (metadata && metadataContext!=null) args.put(metadataContext)
            if (!metadata && seed!=null) args.put(seed)
            val event = subscriptionRead?.takeIf { !metadata && it.source == source && it.work == id }
            val json=event?.detail ?: if(event?.post == true) {
                val target = withContext(Dispatchers.IO) { store.subscriptionPostTarget(event.key, source) }
                if (target == null) {
                    error="内容不存在或已被删除"
                    return@LaunchedEffect
                }
                val found = readSubscriptionPost(siteReader,context,prefs.proxy,source,target,id)
                if (found == null) {
                    error="内容不存在或已被删除"
                    return@LaunchedEffect
                }
                found
            } else if(!metadata && preview?.optString("presentation")=="post" && preview.has("downloadScope")) {
                preview.postDetail(preview.getJSONObject("downloadScope"))
            } else {
                val raw = siteReader.read(context,prefs.proxy) { s, r ->
                    s.browse(source, if(metadata) BrowseMethod.METADATA_DETAIL else BrowseMethod.DETAIL, args.toString(), r)
                }
                withContext(Dispatchers.Default) { JSONObject(raw) }
            }
            if(metadata) validateMetadata(json,site)
            require(json.optString("id",id)==id && json.optString("title").isNotBlank())
            if(!metadata){
                val item=JSONObject().put("id",id)
                for(k in listOf("title","cover","coverImages","coverAspect","coverBlurred","uploaded","tags","tagGroups","authors","author","uploader","subtitle","mediaKind","contentDomain","singleChapterId","voiceNodeType","workCode","editions")){
                    val value=json.opt(k)?.takeUnless {it==JSONObject.NULL || it==""} ?: seed?.opt(k)
                    if(value!=null && value!=JSONObject.NULL)item.put(k,value)
                }
                if(!item.has("mediaKind"))item.put("mediaKind",site.getString("type"))
                if(!item.has("contentDomain"))item.put("contentDomain",site.getString("category"))
                favorite=withContext(Dispatchers.IO){if(prefs.incognito)store.isFavorite(source,id) else store.saveWorkSummary(source,item.toString(),null)}
                state.summary=item
            }
            if (!metadata && subscriptionRead?.source == source && subscriptionRead.work == id) {
                val chapter = subscriptionRead.chapter
                val found = chapter == null || json.optJSONArray("chapters").objects().any { it.optString("id") == chapter } ||
                    json.optString("singleChapterId") == chapter
                if (found) withContext(Dispatchers.IO) { store.readSubscriptionEvent(subscriptionRead.key) }
            }
            if (!prefs.hasBlockRules && !json.optBoolean("coverBlurred") &&
                json.optString("cover").ifBlank { preview?.optString("cover") } == coverOrigin?.key?.url) {
                coverOrigin?.awaitArrival()
            }
            state.related = DetailPageState()
            state.detail=json
        } catch(e:CancellationException){throw e}
        catch(e:Exception){RuntimeJournal.sourceFailure(RuntimeJournal.Event.SourceDetail,e); error=sourceMessage(e)}
    }
    val phoneArticle = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp < 600 &&
        !metadata && (detail?.optString("mediaKind")?.takeIf(String::isNotBlank)
            ?: preview?.optString("mediaKind")?.takeIf(String::isNotBlank) ?: site.optString("type")) == "article" &&
        preview?.optString("presentation") != "post" && detail?.optString("presentation") != "post" &&
        preview?.has("downloadScope") != true && subscriptionRead?.post != true
    val blockedReason = remember(source, id, detail, prefs.filterJson) {
        val loaded = detail
        if (metadata || !prefs.hasBlockRules || loaded == null) null else prefs.contentFilter().use {
            it.workMatch(source, id, loaded.optString("title"), loaded.filterTags(), loaded.filterAuthors())
        }
    }
    var revealed by rememberSaveable(source, id, blockedReason) { mutableStateOf(false) }
    fun reveal(value: Boolean) {
        revealed = value
        showBlocked = value
        android.widget.Toast.makeText(context,prefs.tr(if(value) "已显示屏蔽内容" else "已隐藏屏蔽内容"),android.widget.Toast.LENGTH_SHORT).show()
    }
    val visibilityAction: @Composable () -> Unit = {
        IconButton(onClick={ reveal(!revealed) }) {
            Icon(androidx.compose.ui.res.painterResource(if(revealed) R.drawable.visibility else R.drawable.visibility_off),
                prefs.tr(if(revealed) "隐藏已屏蔽内容" else "显示已屏蔽内容"))
        }
    }
    if (error == null && blockedReason != null && !revealed) {
        DetailBarActions { visibilityAction() }
        Column(Modifier.padding(16.dp)) {
            Text(prefs.tr("已屏蔽作品"), style = MaterialTheme.typography.headlineSmall)
            Text(prefs.tr("包含已屏蔽的内容：{tags}", mapOf("tags" to prefs.tr(blockedReason))))
            TextButton(onClick = { reveal(true) }) { Text(prefs.tr("显示已屏蔽内容")) }
        }
        return
    }
    if (phoneArticle) {
        FeedArticle(store, prefs, source, id, site, catalog, preview, detail, summary, favorite,
            { favorite=it }, images, error, if (blockedReason != null) visibilityAction else null) { attempt++ }
        return
    }
    error?.let {SourceReadFailure(source,it,prefs){attempt++};return}
    val phoneLayout = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp < 600
    val detailPadding = PaddingValues(start=16.dp,end=16.dp,top=if(phoneLayout) 12.dp else 16.dp,bottom=16.dp)
    val item=detail ?: run {
        if (preview != null && coverOrigin != null) {
            Box(Modifier.padding(detailPadding)) {
                DetailOverview(preview, null, site, images, prefs, false, openSite, coverOrigin) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        } else CircularProgressIndicator()
        return
    }
    val title=item.optString("title")
    val capabilities = site.optJSONObject("capabilities")
    val hasResources = !metadata && site.optString("category") == "game" &&
        capabilities?.optBoolean("gameResources") == true && capabilities.optBoolean("resolveGameResource")
    var viewingResources by rememberSaveable(source, id) { mutableStateOf(false) }
    if (hasResources && viewingResources) {
        ModalBottomSheet(onDismissRequest={viewingResources=false},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.85f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                GameResources(store,source,site.optString("name",source),id,title,prefs)
            }
        }
    }
    val isGame=!metadata && site.optString("category")=="onlineGame" && site.optJSONObject("capabilities")?.optBoolean("onlineGame")==true
    var playingGame by rememberSaveable{mutableStateOf(false)}
    if(isGame && playingGame){
        BackHandler{playingGame=false}
        GameScreen(source,id,prefs){playingGame=false};return
    }
    var voice by rememberSaveable {mutableStateOf(initialEpisode!=null)}
    var voiceTrack by rememberSaveable(source,id){mutableStateOf(initialEpisode)}
    val isVoice=!metadata && site.optString("type")=="voice"
    if(isVoice && voice){
        VoiceDirectory(store,prefs,source,id,item,voiceTrack){voice=false}
        return
    }
    val live=!metadata && site.optString("category")=="live"
    var playingLive by rememberSaveable {mutableStateOf(false)}
    if(live && playingLive){
        BackHandler{playingLive=false}
        LivePlayer(source,id,title,site,prefs)
        return
    }
    val isVideo=!live && !metadata && site.optString("type")=="video"
    val isComic=!metadata && site.optString("type")=="comic" && capabilities?.optBoolean("chapter")==true
    val isNovel=!metadata && site.optString("type")=="novel" && capabilities?.optBoolean("textChapter")==true
    val episodes=remember(item,isVideo,isComic,isNovel) {
        val directory=item.optJSONArray("chapters")
        if(!isVideo && !isComic && !isNovel) emptyList()
        else if(directory==null || isVideo && directory.length()==0)listOf(OfflineChapter(item.optString("singleChapterId").ifBlank{"_"},title))
        else directory.objects().mapNotNull { row ->
            row.optString("id").takeIf{it.isNotBlank()}?.let{OfflineChapter(it,row.optString("title").ifBlank{title})}
        }
    }
    val work=remember(item,favorite,episodes){LibraryWork(false,false,null,null,null,site.getString("type"),source,id,title,emptyList(),favorite,null,null,0L,episodes,site.optString("category"),item.optString("mediaKind").ifBlank { null })}
    var migrating by rememberSaveable(source,id) { mutableStateOf(false) }
    if (migrating) {
        FavoriteMigration(store,prefs,listOf(work),onMigrated={attempt++}) { migrating=false }
        return
    }
    val activeEpisode=episodes.find{it.id==watching}
    if(activeEpisode!=null) {
        UseReaderToolbar()
        if (isComic || isNovel) {
            BackHandler { watching = null; previewPage=null }
            if (isNovel) key(activeEpisode.id) { NovelReader(store, work, activeEpisode, prefs) { watching = null } }
            else ChapterReader(store, work, activeEpisode, prefs, { watching=null;previewPage=null },
                previewPage, { previewPage=null }) { watching=it }
        } else VideoReader(store,work,activeEpisode,prefs,{watching=it},{watching=null},item.optString("description"),summary ?: item)
        return
    }
    val blocks=remember(item) {
        if(metadata) item.optJSONArray("images")?.let { list ->
            List(list.length()){i->JSONObject().put("type","image").put("url",list.optJSONObject(i)?.optString("url") ?: list.optString(i)) }
        }.orEmpty() else item.optJSONArray("blocks").objects()
    }
    val articleTags = remember(item, site) { if (site.optString("type") == "article") articleLinks(item, site) else emptyList() }
    val media = remember(blocks) { blocks.filter { it.optString("type") in setOf("image", "video") } }
    val index=selected
    BackHandler(index!=null){selected=null}
    if(index!=null && media.isNotEmpty()){
        DetailGallery(source,id,title,media,index,images,prefs) { selected=it }
        return
    }
    var historyAttempt by remember(source,id){mutableIntStateOf(0)}
    val lastChapter by produceState<Result<DetailResume?>?>(null,source,id,episodes,historyAttempt) {
        if(episodes.isNotEmpty() || isVoice) value=try { Result.success(withContext(Dispatchers.IO){store.detailResume(source,id)}) }
        catch(e:CancellationException){throw e} catch(e:Exception){Result.failure(e)}
    }
    val list=androidx.compose.foundation.lazy.rememberLazyListState()
    var translationOverride by rememberSaveable(source,id) { mutableStateOf(PageTranslation.Default) }
    val translating = translationOverride.enabled(prefs)
    val canReadRelated = !metadata && capabilities?.optBoolean("related") == true
    val canReadComments = !metadata && capabilities?.optBoolean("comments") == true &&
        (if (item.has("commentsAvailable")) item.opt("commentsAvailable") else preview?.opt("commentsAvailable")) != false
    var destination by rememberSaveable(source,id) { mutableStateOf<String?>(null) }
    val navigate: (JSONObject) -> Unit = { destination = it.toString() }
    val route = destination
    val showDestination: @Composable (String) -> Unit = { target ->
        BackHandler { destination = null }
        key(target) { DetailDestination(store,prefs,source,site,catalog,JSONObject(target)) { destination=null } }
    }
    if (commentsPage) {
        val pages = remember(source,id) { mutableStateListOf(CommentPage(null,item.optJSONArray("comments").objects())) }
        val commentState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
        BackHandler { commentsPage=false }
        if (route != null) showDestination(route)
        else DetailComments(source,id,item,site,siteReader,pages,commentState,prefs,images) { url ->
            navigate(JSONObject().put("type","link").put("url",url))
        }
        return
    }
    if (route != null) { showDestination(route); return }
    if (canReadRelated) LoadRelatedPage(source, id, item, siteReader, prefs, state.related)

    val directory = item.optJSONArray("chapters")
    val book = DownloadBook(source,id,title,site.getString("type"),site.optString("category"),
        summary?.optString("cover")?.takeIf(String::isNotBlank),episodes.firstOrNull()?.id.takeIf { directory.objects().isEmpty() })
    var reversed by rememberSaveable(source,id) {mutableStateOf(false)}
    var selection by rememberSaveable(source,id) { mutableStateOf(arrayListOf<String>()) }
    var readAttempt by remember { mutableIntStateOf(0) }
    val readIds by produceState<Result<Set<String>>?>(null,source,id,readAttempt,watching) {
        if(episodes.isNotEmpty()) value=try { Result.success(withContext(Dispatchers.IO){store.readChapterIds(source,id).toSet()}) }
        catch(e:CancellationException){throw e} catch(e:Exception){Result.failure(e)}
    }
    var updating by remember { mutableStateOf(false) }
    var writeFailed by remember { mutableStateOf(false) }
    fun clearSelection(){selection=arrayListOf();writeFailed=false}
    fun toggle(chapter:String){selection=ArrayList(if(chapter in selection) selection-chapter else selection+chapter)}
    fun mark(chapters: List<OfflineChapter>,read:Boolean){
        if (prefs.incognito) { clearSelection();return }
        updating=true
        scope.launch {
            try { withContext(Dispatchers.IO){store.markChaptersRead(source,id,chapters,read)
                if(read && prefs.deleteAfterRead) store.deleteFinishedDownloads(source,id,chapters.map { it.id }) };readAttempt++;clearSelection() }
            catch(e:CancellationException){throw e} catch(e:Exception){writeFailed=true} finally{updating=false}
        }
    }
    BackHandler(selection.isNotEmpty()) {if(!updating)clearSelection()}
    var subscribing by remember(source,id) { mutableStateOf(false) }
    val canSubscribe = !metadata && directory.objects().isNotEmpty() &&
        site.optJSONObject("updateSubscriptions")?.optJSONArray("dimensions").objects().any { it.optString("key")=="work" }
    DetailBarActions {
        if (!metadata) visibilityAction()
        if (canSubscribe) IconButton(enabled=!subscribing,onClick={
            subscribing=true
            scope.launch {
                val message=try {
                    val added=sourceCall(context,prefs.proxy){s,r->s.saveSubscription(store,null,source,"work",id,title,r)}
                    scheduleSubscriptionCheck(context)
                    if(added) "已添加更新订阅" else "该订阅目标已存在"
                } catch(e:CancellationException){throw e}
                catch(_:Exception){"订阅保存失败，请重试"}
                finally{subscribing=false}
                android.widget.Toast.makeText(context,prefs.tr(message),android.widget.Toast.LENGTH_SHORT).show()
            }
        }) {
            Icon(androidx.compose.ui.res.painterResource(R.drawable.subscription_alert),prefs.tr("订阅作品更新"))
        }
        PageTranslationAction(prefs,translationOverride,true) { translationOverride=it }
    }
    LazyColumn(state=list,contentPadding=detailPadding,verticalArrangement=Arrangement.spacedBy(12.dp)){
        item { DetailOverview(item,preview,site,images,prefs,translating,openSite,coverOrigin) {
        if (hasResources) {
            Button(onClick = {
                val resources=list.layoutInfo.visibleItemsInfo.firstOrNull { it.key=="game-resources" }
                if(resources!=null) scope.launch { list.animateScrollToItem(resources.index) } else viewingResources=true
            }) { Text(prefs.tr("查看游戏资源")) }
        }
        if(isGame)Button(onClick={playingGame=true}){Text(prefs.tr("开始游戏"))}
        Row(Modifier.widthIn(max=560.dp).fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),
            verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            if(episodes.isNotEmpty()) {
                val resume=episodes.find{it.id==lastChapter?.getOrNull()?.chapterId}
                val saved=lastChapter?.getOrNull()
                val label=when {
                    isVideo -> prefs.tr(if ((saved?.position ?: 0) > 5) "继续播放" else "立即播放")
                    saved == null || saved.pageCount <= 0 || (saved.chapterId != null && resume == null) -> prefs.tr("开始阅读")
                    isNovel -> {
                        val percent=(100.0*saved.page/(saved.pageCount-1).coerceAtLeast(1)).coerceIn(0.0,100.0).roundToInt()
                        prefs.tr("继续阅读 · {percent}%",mapOf("percent" to percent.toString()))
                    }
                    else -> prefs.tr("继续 {chapter}{page}/{total}",mapOf(
                        "chapter" to saved.chapterTitle?.takeIf { directory != null }?.let { "$it · " }.orEmpty(),
                        "page" to (saved.page.coerceIn(0,saved.pageCount-1)+1).toString(),"total" to saved.pageCount.toString()))
                }
                Button(modifier=Modifier.weight(1f).heightIn(min=48.dp),contentPadding=if(phoneLayout) PaddingValues(horizontal=24.dp) else ButtonDefaults.ContentPadding,enabled=lastChapter?.isSuccess==true,onClick={watching=(resume ?: episodes.first()).id}) {
                    Icon(androidx.compose.ui.res.painterResource(if(isVideo) R.drawable.play_action else R.drawable.read_action),null,Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(label,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
            if(!metadata){
                summary?.let { snapshot ->
                    var editingCategories by rememberSaveable(source,id) { mutableStateOf(false) }
                    if (editingCategories && favorite) {
                        FavoriteCategories(store,prefs,source,id,{ editingCategories=false },"设置分类") { categories ->
                            withContext(Dispatchers.IO) { store.favoriteWithCategories(source,snapshot.toString(),categories) }
                            editingCategories=false
                        }
                    }
                    WorkFavoriteAction(store,prefs,source,id,snapshot,favorite,catalog,{favorite=it},navigate) { enabled,toggle ->
                        if (favorite) {
                            val shape=androidx.compose.foundation.shape.CircleShape
                            Box(Modifier.size(48.dp).combinedClickable(enabled=enabled,
                                role=androidx.compose.ui.semantics.Role.Button,
                                onLongClickLabel=prefs.tr("设置分类"),onLongClick={ editingCategories=true },onClick=toggle),
                                contentAlignment=Alignment.Center) {
                                Surface(shape=shape,color=MaterialTheme.colorScheme.secondaryContainer) {
                                    Box(Modifier.size(40.dp),contentAlignment=Alignment.Center) {
                                        Icon(androidx.compose.ui.res.painterResource(R.drawable.favorites_selected),prefs.tr("取消应用内收藏"))
                                    }
                                }
                            }
                        } else DetailIconButton(enabled=enabled,onClick=toggle) {
                            Icon(androidx.compose.ui.res.painterResource(R.drawable.nav_favorites),prefs.tr("应用内收藏"))
                        }
                    }
                }
                if (isVoice || site.optString("type")=="article" || preview?.optString("presentation")=="post" || item.optString("presentation")=="post") {
                    BundleDownload(store,prefs,book,scope=preview?.optJSONObject("downloadScope") ?: item.optJSONObject("downloadScope"))
                } else if (episodes.isNotEmpty() && (isComic || isNovel || isVideo && capabilities?.optBoolean("videos") == true)) {
                    DetailDownload(store,book,episodes,prefs)
                }
                DetailMoreActions(source,id,item,prefs,favorite,capabilities?.optBoolean("interaction")==true,
                    search={keyword->navigate(JSONObject().put("type","allSites").put("keyword",keyword))},migrate={migrating=true})
            }
        }
        if(lastChapter?.isFailure==true)Failure("加载失败",prefs::tr){historyAttempt++}
        if(live)FlowRow(horizontalArrangement = Arrangement.spacedBy(ParkGap.s)) {
            Button(onClick={playingLive=true}){Text(prefs.tr("播放"))}
            CaptureButton(source,id,title,prefs)
        }
        if(isVoice && lastChapter?.getOrNull()?.chapterId!=null) FilledTonalButton(onClick={
            voiceTrack=lastChapter?.getOrNull()?.chapterId;voice=true
        }){Text(prefs.tr("继续播放"))}
        if(isVoice) {
            val directory = item.optJSONObject("voiceRoot")?.optString("type") == "directory"
            ParkTool(prefs.tr(if (directory) "打开目录" else "播放"),
                if (directory) R.drawable.folder_action else R.drawable.play_action) { voiceTrack = null; voice = true }
        }
        if(canReadComments) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button) {
                commentsPage = true
            }, verticalAlignment = Alignment.CenterVertically) {
                Text(prefs.tr("评论"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Icon(painterResource(R.drawable.settings_next), null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if(metadata) MetadataActions(source,item,site,catalog,prefs,navigate)
        if(!metadata) DetailVersions(item,site,prefs,openRelated,navigate)
        val description=item.optString("description")
        if(description.isNotBlank()) {
            var expanded by rememberSaveable(source,id) { mutableStateOf(false) }
            var clipped by remember(description,translating) { mutableStateOf(false) }
            androidx.compose.foundation.text.selection.SelectionContainer {
                RemoteText(description,translating,prefs,maxLines=if(expanded)Int.MAX_VALUE else 4) { if(!expanded)clipped=it }
            }
            if(expanded || clipped)TextButton(modifier=Modifier.fillMaxWidth(),onClick={expanded=!expanded}) {
                Text(prefs.tr(if(expanded)"收起简介" else "展开简介"))
            }
        }
        } }
        if (metadata && capabilities?.optBoolean("metadataMagnets")==true) item(key="metadata-magnets") {
            MetadataMagnets(source,id,prefs,siteReader)
        }
        if (!metadata) item {
            DetailTags(store, source, site, item, prefs, translationOverride.pageOverride, navigate)
        }
        val translated = item.optString("translatedTitle").ifBlank { item.optString("translation") }
        if (translated.isNotBlank()) item {
            ParkTool(prefs.tr(if (showExtras) "收起扩展信息" else "显示扩展信息"),
                R.drawable.settings_info) { showExtras = !showExtras }
            if (showExtras) Text(translated)
        }
        if (!metadata && item.optJSONArray("blockedBlocks")?.length()?.let { it > 0 } == true) item {
            ParkTool(prefs.tr(if (showBlocked) "隐藏被过滤内容" else "显示被过滤内容"),
                if (showBlocked) R.drawable.visibility_off else R.drawable.visibility) { showBlocked = !showBlocked }
            if (showBlocked) {
                Column {
                    item.optJSONArray("blockedBlocks")!!.objects().forEach { block ->
                        Text(block.optString("text").ifBlank { block.optString("title") })
                    }
                }
            }
        }
        val singlePage=isComic && item.optInt("pages")==1 && episodes.size==1
        if(singlePage) item(key="single-page") {
            SingleComicPage(store,prefs,ChapterKey(source,id,episodes.single().id)) {watching=episodes.single().id}
        }
        if(!singlePage && directory.objects().isNotEmpty() && episodes.isNotEmpty()) {
            item {
                val ids=readIds?.getOrNull().orEmpty()
                val chosen=episodes.filter{it.id in selection}
                if(selection.isEmpty()) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                        val unread=episodes.count{it.id !in ids}
                        val suffix=if(unread>0)prefs.tr("（未读 {count}）",mapOf("count" to unread.toString())) else ""
                        Text(if(isVideo)prefs.tr("选集 · {count}",mapOf("count" to episodes.size.toString()))
                             else prefs.tr("章节 · {count}{unread}",mapOf("count" to episodes.size.toString(),"unread" to suffix)),
                             Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        ParkTool(prefs.tr(if(reversed)"倒序" else "正序"), R.drawable.swap_vertical) { reversed = !reversed }
                    }
                } else {
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(ParkGap.xs)) {
                        Text(prefs.tr("已选 {count}",mapOf("count" to chosen.size.toString())), Modifier.align(Alignment.CenterVertically),
                            style = MaterialTheme.typography.titleMedium)
                        ParkTool(prefs.tr("取消选择"), R.drawable.close_action, enabled = !updating, onClick = ::clearSelection)
                        ParkTool(prefs.tr("全选"), R.drawable.select_action, enabled = !updating) { selection=ArrayList(episodes.map{it.id}) }
                        WorkDownload(store,book,chosen,prefs,selectedOnly=true,onQueued=::clearSelection)
                        if(!isVideo) {
                            for(read in listOf(true,false)) TextButton(enabled=!updating,onClick={mark(chosen,read)}) {
                                Text(prefs.tr(if(read)"标为已读" else "标为未读"))
                            }
                            if(chosen.size==1) TextButton(enabled=!updating,onClick={mark(episodes.takeWhile{it.id!=chosen.first().id},true)}) {
                                Text(prefs.tr("之前的章节标为已读"))
                            }
                        }
                    }
                }
                if(readIds?.isFailure==true) Failure("加载失败",prefs::tr){readAttempt++}
                if(writeFailed) Text(prefs.tr("保存失败，请重试"))
            }
            itemsIndexed(if(reversed)episodes.asReversed() else episodes,key={_,ep->"chapter:"+ep.id}){_,ep->
                val chosen=ep.id in selection
                androidx.compose.material3.Surface(color=if(chosen) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                    Row(Modifier.fillMaxWidth().combinedClickable(enabled=!updating,onLongClick={toggle(ep.id)},onClick={
                        if(selection.isEmpty())watching=ep.id else toggle(ep.id)
                    }).semantics { semanticsSelected=chosen }.heightIn(min=48.dp).padding(horizontal=12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                        Text(ep.title,Modifier.weight(1f))
                        if(ep.id==lastChapter?.getOrNull()?.chapterId)Text(prefs.tr("上次看到这里"))
                        if(ep.id in readIds?.getOrNull().orEmpty())Text(prefs.tr("已读"))
                    }
                }
            }
        }
        if(isComic && (item.optJSONArray("thumbnails").objects().isNotEmpty() || capabilities?.optBoolean("thumbnails")==true)) item {
            DetailPreviews(source,id,item,capabilities?.optBoolean("thumbnails")==true,images,prefs,siteReader,
                enabled=lastChapter?.isSuccess==true && episodes.isNotEmpty()) { index ->
                previewPage=index
                watching=(episodes.find{it.id==lastChapter?.getOrNull()?.chapterId} ?: episodes.first()).id
            }
        }
        itemsIndexed(blocks){_,block->
            when(block.optString("type")){
                "text"->RemoteText(block.optString("text"),translating,prefs,selectable=true)
                "image","video"->{
                    val i=media.indexOf(block)
                    Column(Modifier.fillMaxWidth().clickable { selected=i }) {
                        val image=block.optString(if(block.optString("type")=="image")"url" else "preview")
                        if(block.optString("type")=="image") PostPicture(source,images,block,title,prefs,Modifier.fillMaxWidth())
                        else if(image.isNotEmpty()) OnlinePicture(images,image,title,prefs,modifier=Modifier.fillMaxWidth())
                        if(block.optString("type")=="video")Text(prefs.tr("播放"))
                    }
                }
            }
        }
        if (articleTags.isNotEmpty()) item(key = "article-tags") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((name, url) in articleTags) {
                    AssistChip(onClick = { navigate(JSONObject().put("type", "searchLink").put("source", source).put("url", url)) },
                        label = { Text(translatedTagName(source, name, "", true, translationOverride.pageOverride, prefs),
                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) })
                }
            }
        }
        if(hasResources) item(key="game-resources") {
            if(!viewingResources) GameResources(store,source,site.optString("name",source),id,title,prefs)
        }
        val series = item.optJSONArray("series").objects()
        if (series.isNotEmpty()) item {
            Text(prefs.tr("同系列"),style=MaterialTheme.typography.titleMedium)
            for (row in series) RelatedWork(row,openRelated)
        }
        for (section in item.optJSONArray("relatedSections").objects()) {
            val rows = section.optJSONArray("items").objects()
            if (rows.isNotEmpty()) item {
                Text(section.optString("title"), style = MaterialTheme.typography.titleMedium)
                for (row in rows) RelatedWork(row, openRelated)
            }
        }
        if (canReadRelated || item.optJSONArray("related").objects().isNotEmpty()) item {
            RelatedWorksSection(source, item, canReadRelated, prefs, state.related) { row ->
                RelatedWork(row, openRelated)
            }
        }
        if (!metadata) item { DetailBlockActions(prefs, source, id, item) }
    }
}

@Composable
internal fun DetailGallery(source: String, id: String, title: String, media: List<JSONObject>, index: Int,
                           images: SourceImages?, prefs: ReaderPreferences, select: (Int) -> Unit) {
    val scope=rememberCoroutineScope()
    val pager=rememberPagerState(initialPage=index.coerceIn(media.indices)){media.size}
    var zoom by remember(pager.currentPage){mutableStateOf(false)}
    LaunchedEffect(pager.currentPage){select(pager.currentPage)}
    Text("$title  ${pager.currentPage+1}/${media.size}",Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.titleMedium)
    HorizontalPager(pager,Modifier.fillMaxSize(),userScrollEnabled=!zoom){page->
        val block=media[page]
        if(block.optString("type")=="image")
            PostPicture(source,images,block,title,prefs,Modifier.fillMaxSize(),true,onZoom={if(pager.currentPage==page)zoom=it},
                onStep={step->(page+step).takeIf{it in media.indices}?.let{scope.launch{pager.animateScrollToPage(it)}}})
        else if(page==pager.settledPage) ArticleVideo(source,id,block,page,prefs)
    }
}

@Composable
private fun RelatedWork(row: JSONObject, open: (JSONObject) -> Unit) {
    val workId = row.optString("id")
    if (workId.isNotBlank()) TextButton(onClick = { open(row) }) {
        Text(row.optString("title").ifBlank { workId })
    }
}

@Composable
private fun LoadRelatedPage(
    source: String, workId: String, detail: JSONObject, reader: ManualSiteReader,
    prefs: ReaderPreferences, state: DetailPageState,
) {
    val context = LocalContext.current
    val page = state.requestedPage
    LaunchedEffect(source, workId, state, page, state.retry) {
        if (page <= state.loadedPage || state.failure != null) return@LaunchedEffect
        try {
            val options = JSONObject().put("page", page).put("cursor", state.cursor)
            val args = JSONArray().put(workId).put(options).toString()
            val result = JSONObject(reader.read(context, prefs.proxy) { service, request ->
                service.browse(source, BrowseMethod.RELATED, args, request)
            })
            val previous = if (result.optBoolean("reset")) emptyList()
                else state.rows ?: detail.optJSONArray("related").objects()
            state.rows = (previous + result.getJSONArray("items").objects()).distinctBy { it.getString("id") }
            state.loadedPage = page
            state.cursor = result.opt("cursor") as? String
            state.more = result.optBoolean("hasNext")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            state.failure = sourceMessage(e)
        }
    }
}

@Composable
private fun RelatedWorksSection(
    source: String, detail: JSONObject, remote: Boolean, prefs: ReaderPreferences,
    state: DetailPageState, content: @Composable (JSONObject) -> Unit,
) {
    // 首次显示才发起读取。请求由作品详情持有，简介展开或回收列表条目不会中断它。
    if (remote) LaunchedEffect(state) { if (state.requestedPage == 0) state.requestedPage = 1 }
    val initial = remember(detail) { detail.optJSONArray("related").objects() }
    val rows = state.rows ?: initial
    if (rows.isEmpty() && !remote) return
    Text(prefs.tr("相关作品"), style = MaterialTheme.typography.titleMedium)
    for (row in rows) content(row)
    val failure = state.failure
    when {
        failure != null -> SourceReadFailure(source, failure, prefs) {
            state.failure = null
            state.retry++
        }
        remote && (state.requestedPage == 0 || state.requestedPage > state.loadedPage) ->
            CircularProgressIndicator(Modifier.size(24.dp))
        state.more -> TextButton(onClick = { state.requestedPage = state.loadedPage + 1 }) { Text(prefs.tr("加载更多")) }
    }
}

@Composable
internal fun PostPicture(source:String,images:SourceImages?,block:JSONObject,title:String,prefs:ReaderPreferences,modifier:Modifier,
                        expanded:Boolean=false,onZoom:(Boolean)->Unit={},onStep:(Int)->Unit={}) {
    val resource=block.optJSONObject("resource")
    if(resource==null){
        OnlinePicture(images,block.optString("url"),title,prefs,modifier=modifier,expanded=expanded,onZoom=onZoom,onStep=onStep)
        return
    }
    val context=LocalContext.current
    var attempt by remember(source,block){mutableIntStateOf(0)}
    var bitmap by remember(source,block){mutableStateOf<Bitmap?>(null)}
    var failure by remember(source,block){mutableStateOf<String?>(null)}
    LaunchedEffect(source,block,prefs.proxy,attempt){
        failure=null
        try {
            bitmap=sourceCall(context,prefs.proxy){s,r->s.postImage(source,resource.toString(),r).use{readPreviewBitmap(it.path(),null) ?: throw IOException()}}
        } catch(e:CancellationException){throw e}
        catch(e:Exception){failure=sourceMessage(e)}
    }
    Box(modifier,contentAlignment=androidx.compose.ui.Alignment.Center) {
        val image=bitmap
        when {
            failure!=null -> SourceReadFailure(source,failure!!,prefs){attempt++}
            image!=null -> ArticleBitmap(image,title,expanded,onZoom,onStep,8f)
            else -> CircularProgressIndicator(Modifier.size(24.dp))
        }
    }
}

@Composable
private fun ArticleVideo(source:String,work:String,block:JSONObject,page:Int,prefs:ReaderPreferences) {
    val episode=block.optString("episodeId").ifBlank {block.optString("id").ifBlank {"media:$page"}}
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val player=remember{createParkPlayer(context)}
    var failed by remember{mutableStateOf(false)}
    var retry by remember{mutableIntStateOf(0)}
    DisposableEffect(player,lifecycle){
        val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_PAUSE)player.pause()}
        val listener=object:Player.Listener{override fun onPlayerError(error:PlaybackException){failed=true}}
        player.addListener(listener);lifecycle.addObserver(observer)
        onDispose{lifecycle.removeObserver(observer);player.removeListener(listener);player.release()}
    }
    LaunchedEffect(source,work,episode,retry){
        val request=Request()
        val watcher=launch(start=CoroutineStart.UNDISPATCHED){try{awaitCancellation()}finally{request.cancel()}}
        var session:PostVideo?=null
        try{
            failed=false
            val local=withContext(Dispatchers.IO){
                val attachment=JSONObject(block.toString())
                if(!attachment.has("episodeId") && !attachment.has("resource") && attachment.optString("url").isBlank()) attachment.put("episodeId",episode)
                session=AndroidSources.get(context,prefs.proxy).openPostVideo(source,work,episode,attachment.toString(),request)
                requireNotNull(session).location()
            }
            player.awaitVideoSurface()
            player.setMediaItem(MediaItem.fromUri(local));player.prepare()
            player.playWhenReady=lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            awaitCancellation()
        }catch(e:CancellationException){throw e}
        catch(_:Exception){failed=true}
        finally{withContext(NonCancellable){watcher.cancelAndJoin();session?.close();request.close()}}
    }
    if(failed)Failure("媒体播放失败",prefs::tr){retry++}
    else AndroidView(factory={PlayerView(it).apply{this.player=player}},modifier=Modifier.fillMaxSize())
}

@Composable
private fun SingleComicPage(store:ProgressStore,prefs:ReaderPreferences,key:ChapterKey,open:()->Unit) {
    val context=LocalContext.current
    var attempt by remember(key){mutableIntStateOf(0)}
    var image by remember(key){mutableStateOf<Bitmap?>(null)}
    var error by remember(key){mutableStateOf<String?>(null)}
    LaunchedEffect(key,attempt,prefs.proxy){
        error=null
        try {
            image=nativeRequest { request->
                val pages=try {store.chapterImages(key,context.cacheDir.path)}
                    catch(_:StorageException.UnavailableDownload){AndroidSources.get(context,prefs.proxy).comicChapter(store,key,request)}
                pages.use {decode(it,0,false,request)}
            }
        } catch(e:CancellationException){throw e}
        catch(e:Exception){error=sourceMessage(e)}
    }
    val value=image
    when {
        error!=null -> SourceReadFailure(key.source,error!!,prefs){attempt++}
        value==null -> CircularProgressIndicator()
        else -> Image(value.asImageBitmap(),prefs.tr("阅读"),Modifier.fillMaxWidth().aspectRatio(value.width.toFloat()/value.height).clickable(onClick=open),contentScale=ContentScale.Fit)
    }
}
