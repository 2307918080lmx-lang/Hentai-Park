package com.hentaipark.hentai_park

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalConfiguration
import android.content.res.Configuration
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalLayoutDirection
import uniffi.park_ffi.*
import java.io.IOException
import kotlin.math.abs

internal fun readBitmap(path: String, maxPixels: Long = 8_000_000L): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (options.outWidth.toLong() * options.outHeight / options.inSampleSize / options.inSampleSize > maxPixels)
        options.inSampleSize *= 2
    return BitmapFactory.decodeFile(path, options)
}

internal fun decode(pages: ChapterImages, index: Int, crop: Boolean, request: Request): Bitmap {
    repeat(2) {
        pages.image(index, crop, false, request).use { asset ->
            readBitmap(asset.path())?.let { return it }
            asset.invalidate()
        }
    }
    throw IOException()
}

internal class ComicPages(val native: ChapterImages?, val folder: FolderChapter?) {
    fun read(index: Int, crop: Boolean, request: Request): Bitmap =
        folder?.decode(index) ?: decode(checkNotNull(native), index, crop, request)
}

@Composable
internal fun ChapterReader(store: ProgressStore, work: LibraryWork, chapter: OfflineChapter,
                          prefs: ReaderPreferences, back: () -> Unit, initialPage: Int? = null,
                          initialPageConsumed: () -> Unit = {}, folder: FolderChapter? = null,
                          openChapter: (String)->Unit) {
    val overlay = rememberSaveable(work.source, work.workId) { mutableStateOf(false) }
    var fromChapterButton by rememberSaveable(work.source, work.workId) { mutableStateOf<String?>(null) }
    key(work.source, work.workId, chapter.id) {
        ComicChapterContent(store, work, chapter, prefs, back, overlay, folder,
            if (fromChapterButton == chapter.id) 0 else initialPage, {
                fromChapterButton = null
                initialPageConsumed()
            }) { target ->
            fromChapterButton = target
            openChapter(target)
        }
    }
}

@Composable
private fun ComicChapterContent(store: ProgressStore, work: LibraryWork, chapter: OfflineChapter,
                                prefs: ReaderPreferences, back: () -> Unit, overlayState: MutableState<Boolean>,
                                folder: FolderChapter?,
                                initialPage: Int?, initialPageConsumed: () -> Unit, openChapter: (String)->Unit) {
    val activity = androidx.activity.compose.LocalActivity.current as? MainActivity
    DisposableEffect(activity) {
        activity?.readerSystemBars = true
        onDispose { activity?.readerSystemBars = false }
    }
    val key = remember { ChapterKey(work.source, work.workId, chapter.id) }
    val request = remember { Request() }
    DisposableEffect(request) { onDispose { request.cancel(); request.close() } }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var pages by remember { mutableStateOf<ComicPages?>(null) }
    var count by remember { mutableIntStateOf(0) }
    var fromDownload by remember { mutableStateOf(false) }
    DisposableEffect(pages) {
        val current = pages
        onDispose { current?.native?.close() }
    }
    var page by remember { mutableIntStateOf(0) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var bitmapCropped by remember { mutableStateOf(false) }
    var previousTime by remember { mutableLongStateOf(0L) }
    var savedPage by remember { mutableIntStateOf(-1) }
    val progressLock = remember { Mutex() }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var accessProblem by remember(key) { mutableStateOf<SourceFailure?>(null) }
    var pending by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var opened by remember { mutableStateOf(false) }
    var endPanel by remember { mutableStateOf(false) }
    var mode by remember { mutableIntStateOf(work.readerMode ?: prefs.readerMode) }
    var overridden by remember { mutableStateOf(work.readerMode != null) }
    var options by remember { mutableStateOf(false) }
    var overlay by overlayState
    var choosingMode by remember { mutableStateOf(false) }
    var selectedPage by remember { mutableStateOf<Int?>(null) }
    var strip by remember { mutableStateOf<LazyListState?>(null) }
    var known by remember { mutableStateOf(emptyList<Double>()) }
    var secondHalf by remember { mutableStateOf(false) }
    var companion by remember { mutableStateOf<Pair<Int,Bitmap>?>(null) }
    var companionCropped by remember { mutableStateOf(false) }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val dual = mode != 0 && (prefs.readerDual == "always" || prefs.readerDual == "landscape" && landscape)
    val spreads = remember(known,dual,prefs.readerCoverSingle,prefs.readerSplitWide,mode) {
        if (mode == 0) emptyList() else comicSpreads(known,dual,prefs.readerCoverSingle,prefs.readerSplitWide,mode==2)
    }
    val firstSpread = remember(spreads,page) { spreads.indexOfFirst { page in it.first..it.last } }
    val screen = firstSpread + if(secondHalf && firstSpread>=0 && spreads[firstSpread].half!=0) 1 else 0
    val spread = spreads.getOrNull(screen)
    LaunchedEffect(attempt) {
        loading = true; error = null; accessProblem = null
        try {
            if (folder != null) {
                val index = (if (opened) page else folder.position).coerceIn(0, folder.size - 1)
                val image = withContext(Dispatchers.IO) { folder.decode(index) }
                pages = ComicPages(null, folder)
                count = folder.size
                fromDownload = true
                known = List(count) { if (it == index) image.width.toDouble() / image.height else 0.0 }
                page = index
                savedPage = index
                bitmap = image
                bitmapCropped = prefs.crop
                opened = true
                return@LaunchedEffect
            }
            var pendingHandle: ChapterImages? = null
            var local=false
            val loaded = try {
                withContext(Dispatchers.IO) {
                    pendingHandle = try {
                        store.chapterImages(key, context.cacheDir.path).also { local=true }
                    } catch (missing: StorageException.UnavailableDownload) {
                        if (work.downloaded) throw missing
                        AndroidSources.get(context, prefs.proxy).comicChapter(store, key, request)
                    }
                }
                checkNotNull(pendingHandle).also { pages = ComicPages(it, null); pendingHandle = null }
            } finally { pendingHandle?.close() }
            count = loaded.count(); fromDownload=local
            known = loaded.aspects()
            val (progress, storedMode) = withContext(Dispatchers.IO) { store.read(key) to store.readerMode(key) }
            mode = storedMode ?: prefs.readerMode
            overridden = storedMode != null
            val index = (initialPage?.takeUnless { opened }?.toLong() ?: progress?.pageIndex ?: work.historyPage.takeIf { work.historyChapter == chapter.id } ?: 0L)
                .coerceIn(0L, (count - 1).toLong()).toInt()
            val cropped = prefs.crop
            val image = withContext(Dispatchers.IO) { decode(loaded, index, cropped, request) }
            var committed = progress?.pageUpdatedMs ?: 0L
            val resumeChapter = if(prefs.incognito || opened)chapter.id else withContext(Dispatchers.IO) {
                store.lastReadChapter(work.source,work.workId)
            }
            if (!prefs.incognito && !opened && (initialPage!=null || resumeChapter!=chapter.id || !work.downloaded && committed==0L)) {
                val first = PageTurn(key, chapter.id, chapter.title, index.toLong(), count.toLong(), maxOf(committed+1,System.currentTimeMillis()))
                committed = withContext(Dispatchers.IO) { store.turnReaderPage(first,prefs.deleteAfterRead,request).pageUpdatedMs ?: 0L }
            }
            page = index; savedPage = index; bitmap = image; bitmapCropped = cropped; opened = true
            if (initialPage != null) initialPageConsumed()
            if (known[index] == 0.0) known = known.toMutableList().also { it[index] = image.width.toDouble()/image.height }
            previousTime = committed
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: StorageException) { error = if (work.downloaded) storageMessage(e) else "图片加载失败" }
        catch (e: SourceFailure) { accessProblem = e; error = sourceMessage(e) }
        catch (e: Exception) { error = "加载失败" }
        finally { loading = false }
    }
    DisposableEffect(pages, page, bitmap != null, prefs.preloadPages, prefs.crop) {
        val current = pages?.native ?: return@DisposableEffect onDispose {}
        val first = page + 1
        val limit = minOf(count, first + prefs.preloadPages)
        if (bitmap == null || first >= limit) return@DisposableEffect onDispose {}
        val cropped = prefs.crop
        val preload = Request()
        val job = scope.launch(Dispatchers.IO) {
            for (ahead in first until limit) {
                ensureActive()
                try { current.image(ahead, cropped, true, preload).close() }
                catch (_: StorageException) { break }
            }
        }
        onDispose { preload.cancel(); job.cancel(); job.invokeOnCompletion { preload.close() } }
    }
    suspend fun savePosition(target:Int, visibleAt:Int? = null) {
        progressLock.withLock {
            if (visibleAt != null && (loading || page != visibleAt || mode == 0)) return
            if (savedPage == target) return
            val time = maxOf(System.currentTimeMillis(), previousTime + 1)
            if (!prefs.incognito) withContext(Dispatchers.IO) {
                if (folder != null) folder.savePosition(target)
                else store.turnReaderPage(PageTurn(key, chapter.id, chapter.title, target.toLong(), count.toLong(), time),prefs.deleteAfterRead, request)
            }
            previousTime = time
            savedPage = target
        }
    }
    LaunchedEffect(pages,spread,page,prefs.crop,loading) {
        val current=pages ?: return@LaunchedEffect
        if(loading || bitmap==null || spread==null || mode==0)return@LaunchedEffect
        val anchor = page.takeIf { it in spread.first..spread.last } ?: return@LaunchedEffect
        val crop=prefs.crop
        try {
            if(spread.first!=spread.last) {
                val other=if(page==spread.first) spread.last else spread.first
                if(companion?.first!=other || companionCropped!=crop) {
                    companion=other to withContext(Dispatchers.IO){current.read(other,crop,request)}
                    companionCropped=crop
                }
            }
            savePosition(spread.last, visibleAt=anchor)
        } catch(e:CancellationException){throw e}
        catch(e:StorageException){error=storageMessage(e)}
        catch(_:Exception){error="图片加载失败"}
    }
    fun turn(target: Int) {
        val current = pages ?: return
        val next=spreads.getOrNull(target) ?: return
        if (loading) return
        loading = true; error = null; accessProblem = null; pending = target
        scope.launch {
            try {
                val crop=prefs.crop
                // 同一张跨页图左右切换时，复用当前画质、裁边设置一致的解码结果。
                val samePage = bitmap?.takeIf { next.half != 0 && next.first == page && bitmapCropped == crop }
                val images = if (samePage != null) mapOf(next.first to samePage) else withContext(Dispatchers.IO) {
                    (next.first..next.last).associateWith { current.read(it,crop,request) }
                }
                savePosition(next.last)
                page = next.first
                bitmap = images.getValue(next.first)
                bitmapCropped = crop
                companion = if (next.first!=next.last) next.last to images.getValue(next.last) else null
                companionCropped=crop
                secondHalf=next.half!=0 && target>0 && spreads[target-1].first==next.first
                if (images.keys.any{known[it]==0.0}) known=known.toMutableList().also{list->images.forEach{(i,b)->list[i]=b.width.toDouble()/b.height}}
                pending = null
            } catch (cancel: CancellationException) { throw cancel }
            catch (e: StorageException) { error = if (e is StorageException.InvalidDownload || e is StorageException.UnavailableDownload) "图片加载失败" else "保存失败，请重试" }
            catch (e: SourceFailure) { accessProblem = e; error = sourceMessage(e) }
            catch (e: Exception) { error = "图片加载失败" }
            finally { loading = false }
        }
    }
    val settings=prefs.comicOptions
    val chapterIndex=remember(work.chapters,chapter.id) { work.chapters.indexOfFirst { it.id==chapter.id } }
    fun changeChapter(delta:Int) {
        val next=work.chapters.getOrNull(chapterIndex+delta)
        if(next!=null) openChapter(next.id)
        else if(delta>0) android.widget.Toast.makeText(context,prefs.tr("已经是最后一页了"),android.widget.Toast.LENGTH_SHORT).show()
    }
    fun move(delta:Int) {
        if(loading)return
        if(endPanel && delta<0){endPanel=false;return}
        if(mode==0) {
            val scroll=strip ?: return
            if(delta>0 && !scroll.canScrollForward) changeChapter(1)
            else scope.launch { val step=delta*(scroll.layoutInfo.viewportEndOffset-scroll.layoutInfo.viewportStartOffset)*.85f
                if(settings.flag("readerAnimate")) scroll.animateScrollBy(step) else scroll.scrollBy(step) }
        } else if(delta>0 && screen==spreads.lastIndex) changeChapter(1) else turn(screen+delta)
    }
    val handleKey by rememberUpdatedState<(Int)->Boolean> handler@{ code ->
        if (options || choosingMode || selectedPage != null) return@handler false
        if (code == android.view.KeyEvent.KEYCODE_ESCAPE) { back(); return@handler true }
        val delta=when(code) {
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> if(settings.flag("volumeKeyPaging")) 1 else 0
            android.view.KeyEvent.KEYCODE_VOLUME_UP -> if(settings.flag("volumeKeyPaging")) -1 else 0
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if(mode==2) -1 else 1
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> if(mode==2) 1 else -1
            android.view.KeyEvent.KEYCODE_DPAD_DOWN,android.view.KeyEvent.KEYCODE_PAGE_DOWN,android.view.KeyEvent.KEYCODE_SPACE -> 1
            android.view.KeyEvent.KEYCODE_DPAD_UP,android.view.KeyEvent.KEYCODE_PAGE_UP -> -1
            else -> 0
        }
        if(delta!=0){move(delta);true}else false
    }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (lifecycleState == Lifecycle.State.RESUMED && !options && !choosingMode && selectedPage == null) {
        DisposableEffect(activity) {
            activity?.readerKey = { handleKey(it) }
            onDispose { activity?.readerKey = null }
        }
        val view = androidx.compose.ui.platform.LocalView.current
        val keepScreenOn = settings.flag("keepScreenOn")
        DisposableEffect(view, keepScreenOn) {
            val previous = view.keepScreenOn
            view.keepScreenOn = keepScreenOn
            onDispose { view.keepScreenOn = previous }
        }
        val orientation = settings.choice("readerOrientation")
        DisposableEffect(activity, orientation) {
            val previous = activity?.requestedOrientation
            activity?.requestedOrientation = when (orientation) {
                "portrait" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            onDispose { if (previous != null) activity.requestedOrientation = previous }
        }
    }
    DisposableEffect(activity,overlay,options) {
        val bars=activity?.let{androidx.core.view.WindowCompat.getInsetsController(it.window,it.window.decorView)}
        val types=androidx.core.view.WindowInsetsCompat.Type.systemBars()
        val previous=bars?.systemBarsBehavior
        if(overlay || options) bars?.show(types) else {
            bars?.systemBarsBehavior=androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars?.hide(types)
        }
        onDispose{bars?.show(types); if(previous!=null) bars.systemBarsBehavior=previous}
    }
    val gray=settings.flag("readerGrayscale");val inverse=settings.flag("readerInvert")
    val filter=remember(gray,inverse){
        if(!gray && !inverse)null else {
            val matrix=android.graphics.ColorMatrix().apply {if(gray)setSaturation(0f)}
            if(inverse)matrix.postConcat(android.graphics.ColorMatrix(floatArrayOf(-1f,0f,0f,0f,255f,0f,-1f,0f,0f,255f,0f,0f,-1f,0f,255f,0f,0f,0f,1f,0f)))
            ColorFilter.colorMatrix(ColorMatrix(matrix.array))
        }
    }
    suspend fun selectMode(value:Int?) {
        val selectedPage=page
        val cropped = prefs.crop
        val image=if(mode==0) pages?.let { current -> withContext(Dispatchers.IO){current.read(selectedPage,cropped,request)} } else null
        withContext(Dispatchers.IO){
            if (folder != null) folder.saveMode(value) else store.setReaderMode(key,value)
        }
        if(image!=null){bitmap=image;bitmapCropped=cropped}
        secondHalf=false;endPanel=false;overridden=value!=null;mode=value ?: prefs.readerMode
    }
    val crop=prefs.crop
    LaunchedEffect(crop) {
        val images=pages ?: return@LaunchedEffect
        val selectedPage=page
        try {
            val result=withContext(Dispatchers.IO){images.read(selectedPage,crop,request)}
            if(page==selectedPage && pages===images){bitmap=result;bitmapCropped=crop}
        }
        catch(e:CancellationException){throw e}catch(_:Exception){error="图片加载失败"}
    }
    val tap by rememberUpdatedState<(Float,Float)->Unit> { x,y ->
        val delta=if(overlay)0 else settings.tapDirection(x,y,mode)
        if(delta==0)overlay=!overlay else move(delta)
    }
    val background = when (settings.choice("readerBackground")) {
        "gray" -> Color(0xff303030)
        "white" -> Color.White
        else -> Color.Black
    }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val zoomState = remember(mode,if(mode==0) 0 else screen) { mutableFloatStateOf(1f) }
    var zoom by zoomState
    val zoomed by remember(zoomState) { derivedStateOf { zoomState.floatValue > 1f } }
    var offset by remember(mode,if(mode==0) 0 else screen) { mutableStateOf(Offset.Zero) }
    fun transform(target:Float,center:Offset,pan:Offset) {
        val scale=target.coerceIn(1f,4f)
        val delta=(offset-center)*(scale/zoom)+center+pan
        offset=Offset(delta.x.coerceIn(viewport.width*(1f-scale),0f),delta.y.coerceIn(viewport.height*(1f-scale),0f))
        zoom=scale
    }
    val gesture=rememberTransformableState { scale,pan,_ ->
        transform(zoom*scale,Offset(viewport.width*.5f,viewport.height*.5f),pan)
    }
    val held by rememberUpdatedState<(Offset)->Unit> { position ->
        if(bitmap!=null && !overlay && folder == null) {
            val local=(position-offset)/zoom
            selectedPage=if(mode==0) strip?.layoutInfo?.visibleItemsInfo?.firstOrNull {
                local.y>=it.offset && local.y<it.offset+it.size && it.index<count
            }?.index ?: page
            else if(spread!=null && spread.first!=spread.last && ((local.x<viewport.width/2f) != (mode==2))) spread.first
            else spread?.last ?: page
        }
    }
    val doubleTap by rememberUpdatedState<(Offset)->Unit> { at -> if(!overlay)transform(if(zoom>1.01f)1f else 2.5f,at,Offset.Zero) }
    fun export(index:Int,share:Boolean) {
        val images=pages?.native ?: return
        scope.launch {
            try {
                val send=withContext(Dispatchers.IO) {
                    images.image(index,prefs.crop,false,request).use { asset ->
                        exportReaderPage(context,java.io.File(asset.path()),work.workId,index,share)
                    }
                }
                if(send!=null)context.startActivity(android.content.Intent.createChooser(send,prefs.tr("分享图片")))
                else android.widget.Toast.makeText(context,prefs.tr("已保存到相册"),android.widget.Toast.LENGTH_SHORT).show()
            }catch(e:CancellationException){throw e}
            catch(_:Exception){android.widget.Toast.makeText(context,prefs.tr("保存失败，请重试"),android.widget.Toast.LENGTH_SHORT).show()}
        }
    }
    var permissionPage by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Int?>(null) }
    val permission=androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        val index=permissionPage
        permissionPage=null
        if(granted && index!=null)export(index,false)
        else android.widget.Toast.makeText(context,prefs.tr("需要相册权限才能保存图片"),android.widget.Toast.LENGTH_SHORT).show()
    }
    Box(Modifier.fillMaxSize().background(background).onSizeChanged{viewport=it}.clipToBounds()) {
        bitmap?.let {
            val label = if(mode!=0 && spread!=null && spread.first!=spread.last) "${spread.first+1}-${spread.last+1} / $count" else "${page+1} / $count"
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures(onTap={tap(it.x/size.width.coerceAtLeast(1),it.y/size.height.coerceAtLeast(1))},
                    onDoubleTap={doubleTap(it)},onLongPress={held(it)})
            }.transformable(gesture,canPan={zoom>1f}).graphicsLayer{
                transformOrigin=TransformOrigin(0f,0f);scaleX=zoom;scaleY=zoom;translationX=offset.x;translationY=offset.y
            }) {
            if(mode==0 && pages!=null) {
                val scroll=rememberLazyListState(initialFirstVisibleItemIndex=page)
                DisposableEffect(scroll){strip=scroll;onDispose{strip=null}}
                ComicStrip(pages!!,known,page,it,prefs,filter,scroll,!zoomed,attempt,{ target ->
                    savePosition(target); page = target
                },{ error="保存失败，请重试" }) {
                    ComicChapterEnd(prefs,chapterIndex in 0 until work.chapters.lastIndex,{changeChapter(1)},back)
                }
            } else Box(Modifier.fillMaxSize().semantics(mergeDescendants = true) {
                customActions = buildList {
                    if (!loading && screen > 0) add(CustomAccessibilityAction(prefs.tr("上一页")) { turn(screen - 1); true })
                    if (!loading && screen >= 0 && screen < spreads.lastIndex) add(CustomAccessibilityAction(prefs.tr("下一页")) { turn(screen + 1); true })
                }
            }.pointerInput(spreads, mode, screen, loading, zoomed) {
                if(zoom>1f)return@pointerInput
                var distance = 0f
                detectHorizontalDragGestures(onDragStart = { distance = 0f }, onDragEnd = {
                    if (abs(distance) >= 48.dp.toPx()) {
                        val next = (distance < 0) != (mode==2)
                        if(next && screen==spreads.lastIndex && chapterIndex in 0 until work.chapters.lastIndex)endPanel=true
                        else if(!next && endPanel)endPanel=false
                        else if(screen<spreads.lastIndex || !next)move(if(next)1 else -1)
                    }
                }) { change, delta -> change.consume(); distance += delta }
            }) {
                if(endPanel && chapterIndex in 0 until work.chapters.lastIndex) Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
                    ComicChapterEnd(prefs,true,{changeChapter(1)},back)
                } else {
                    val frame=ComicFrame(screen,spread ?: ComicSpread(page,page),page,it,companion,count,mode==2)
                    ComicPagedImage(frame,filter,settings.flag("readerAnimate"))
                }
            }
            }
            if(settings.amount("readerDim")>0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha=settings.amount("readerDim"))))
            if(settings.amount("readerWarm")>0f) Box(Modifier.fillMaxSize().background(Color(0xffff9800).copy(alpha=settings.amount("readerWarm"))))
            if(!overlay && settings.flag("readerShowPageNumber")) Surface(Modifier.align(Alignment.BottomEnd).padding(12.dp), color = Color.Black.copy(alpha = .7f),
                shape = MaterialTheme.shapes.small) {
                Text(label, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Color.White,
                    style = LocalTextStyle.current.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr))
            }
        }
        if(overlay) {
            Surface(Modifier.align(Alignment.TopCenter).fillMaxWidth(),color=Color.Black.copy(alpha=.8f),contentColor=Color.White) {
                Row(Modifier.statusBarsPadding(),verticalAlignment=Alignment.CenterVertically) {
                    IconButton(onClick=back){Icon(painterResource(R.drawable.back_action),prefs.tr("返回"))}
                    Column(Modifier.weight(1f)){Text(work.title,maxLines=1);Text(listOfNotNull(chapter.title,prefs.tr("离线阅读").takeIf { fromDownload }).joinToString(" · "),maxLines=1,style=MaterialTheme.typography.labelMedium)}
                    Box {
                        IconButton(onClick={choosingMode=true}){Icon(painterResource(R.drawable.list_action),prefs.tr("阅读模式（仅本作）"))}
                        DropdownMenu(choosingMode,onDismissRequest={choosingMode=false}){
                            comicModes.forEachIndexed { value,label -> DropdownMenuItem(text={Text(prefs.tr(label))},onClick={
                                choosingMode=false;scope.launch {try{selectMode(value)}catch(e:CancellationException){throw e}catch(_:Exception){error="保存失败，请重试"}}
                            }) }
                        }
                    }
                    IconButton(onClick={options=true}){Icon(painterResource(R.drawable.tune),prefs.tr("阅读设置"))}
                }
            }
            if(count>0) Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth(),color=Color.Black.copy(alpha=.8f),contentColor=Color.White){
                ComicProgressBar(page,count,!loading,prefs,chapterIndex,work.chapters.size,::changeChapter) { at ->
                    if(mode==0)scope.launch {strip?.scrollToItem(at)} else {
                        endPanel=false
                        turn(spreads.indexOfFirst {at in it.first..it.last})
                    }
                }
            }
        }
        if(options) ComicSettings(prefs, mode, overridden, ::selectMode) { options=false }
        selectedPage?.let { index ->
            @OptIn(ExperimentalMaterial3Api::class)
            ModalBottomSheet(onDismissRequest={selectedPage=null}) {
                Text(prefs.tr("第 {value0} 页",mapOf("value0" to (index+1).toString())),Modifier.padding(16.dp),style=MaterialTheme.typography.titleMedium)
                TextButton(onClick={selectedPage=null;export(index,true)},modifier=Modifier.fillMaxWidth()){Text(prefs.tr("分享图片"))}
                TextButton(onClick={
                    selectedPage=null
                    val write=android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                    if(android.os.Build.VERSION.SDK_INT<29 && androidx.core.content.ContextCompat.checkSelfPermission(context,write)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
                        permissionPage=index;permission.launch(write)
                    } else export(index,false)
                },modifier=Modifier.fillMaxWidth()){Text(prefs.tr("保存到相册"))}
            }
        }
        if (loading && bitmap == null) CircularProgressIndicator(Modifier.align(Alignment.Center))
        error?.let { message ->
            Surface(Modifier.align(Alignment.Center), shape = MaterialTheme.shapes.medium) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    SourceRetry(work.source, prefs, accessProblem, message) {
                        val index = pending
                        if (index == null) attempt++ else turn(index)
                    }
                }
            }
        }
    }
}
