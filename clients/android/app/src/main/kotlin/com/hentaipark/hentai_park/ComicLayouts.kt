package com.hentaipark.hentai_park

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.park_ffi.Request

internal data class ComicSpread(val first:Int, val last:Int, val half:Int = 0)

internal fun comicSpreads(aspects: List<Double>, dual:Boolean, cover:Boolean, split:Boolean, rtl:Boolean):List<ComicSpread> = buildList {
    var i = 0
    while (i < aspects.size) {
        if (dual && !(cover && i == 0) && aspects[i] <= 1.0 && i+1 < aspects.size && aspects[i+1] <= 1.0) {
            add(ComicSpread(i,i+1)); i+=2
        } else {
            if (!dual && split && aspects[i]>1.0) {
                add(ComicSpread(i,i,if (rtl) 1 else -1)); add(ComicSpread(i,i,if (rtl) -1 else 1))
            } else add(ComicSpread(i,i))
            i++
        }
    }
}

@Composable
internal fun ComicStrip(pages:ComicPages, aspects:List<Double>, initial:Int, first:Bitmap, prefs:ReaderPreferences,
                       filter:androidx.compose.ui.graphics.ColorFilter?, scroll:LazyListState, canScroll:Boolean, retry:Int, commit:suspend (Int)->Unit, failed:()->Unit, end:@Composable ()->Unit) {
    // 列表只跟踪哪些页已就绪，位图由单个列表项持有，避免每次解码完成时重组所有可见图片。
    val ready=remember(pages){mutableStateMapOf<Int,Unit>()}
    val firstPage=remember(pages){Triple(initial,first,prefs.crop)}
    val currentCommit by rememberUpdatedState(commit)
    var userScrolled by remember(pages){mutableStateOf(false)}
    LaunchedEffect(scroll) {
        snapshotFlow{scroll.isScrollInProgress}.collect { active -> if(active) userScrolled=true }
    }
    LaunchedEffect(scroll,retry) {
        snapshotFlow {
            val layout=scroll.layoutInfo
            val height=layout.viewportEndOffset-layout.viewportStartOffset
            layout.visibleItemsInfo.firstOrNull {
                it.offset+it.size>layout.viewportStartOffset+height*.1 && it.offset<layout.viewportEndOffset-height*.1
            }?.index?.takeIf { userScrolled && ready.containsKey(it) }
        }.collect { index ->
            if (index!=null) {
                try { currentCommit(index) }
                catch(e:CancellationException){throw e}
                catch(_:Exception){failed()}
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize(),state=scroll,userScrollEnabled=canScroll,verticalArrangement=Arrangement.spacedBy(prefs.comicOptions.amount("readerGap").dp)) {
        items(aspects.size,key={it}) { index ->
            val request=remember(pages,index,retry){Request()}
            DisposableEffect(request){onDispose{request.cancel();request.close();ready.remove(index)}}
            var decoded by remember(request){mutableStateOf<Bitmap?>(null)}
            var failure by remember(index,retry){mutableStateOf(false)}
            var refresh by remember(index){mutableIntStateOf(0)}
            LaunchedEffect(request,refresh,prefs.crop) {
                try {
                    failure=false
                    val crop = prefs.crop
                    decoded=if (index==firstPage.first && firstPage.third==crop && refresh==0) firstPage.second else withContext(Dispatchers.IO) { pages.read(index,crop,request) }
                    ready[index]=Unit
                } catch(e:CancellationException){throw e}
                catch(_:Exception){failure=true}
            }
            val image=decoded
            if (image!=null) {
                Image(remember(image){image.asImageBitmap()},"${index+1} / ${aspects.size}",Modifier.fillMaxWidth().aspectRatio(image.width.toFloat()/image.height),contentScale=ContentScale.FillWidth,colorFilter=filter)
            } else Box(Modifier.fillMaxWidth().aspectRatio(aspects[index].takeIf{it>0}?.toFloat() ?: .72f),contentAlignment=Alignment.Center) {
                if(failure) Button(onClick={refresh++}){Text(prefs.tr("重试"))} else CircularProgressIndicator()
            }
        }
        item(key="chapter-end") { end() }
    }
}

internal data class ComicFrame(val screen:Int,val spread:ComicSpread,val page:Int,val image:Bitmap,
    val companion:Pair<Int,Bitmap>?,val count:Int,val rtl:Boolean)

@Composable
internal fun ComicPagedImage(frame:ComicFrame,filter:ColorFilter?,animate:Boolean) {
    AnimatedContent(frame,modifier=Modifier.fillMaxSize(),contentKey={it.screen},transitionSpec={
        if(animate && initialState.screen!=targetState.screen){
            val sign=if ((targetState.screen>initialState.screen) != targetState.rtl) 1 else -1
            slideInHorizontally(tween(220)){sign*it} togetherWith slideOutHorizontally(tween(220)){-sign*it}
        }else EnterTransition.None togetherWith ExitTransition.None
    },label="Comic page") { f ->
        val spread=f.spread
        if(spread.first!=spread.last){
            CompositionLocalProvider(LocalLayoutDirection provides if(f.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr){
                Row(Modifier.fillMaxSize(),verticalAlignment=Alignment.CenterVertically) {
                    for(index in spread.first..spread.last){
                        val image=if(index==f.page)f.image else f.companion?.takeIf{it.first==index}?.second
                        Box(Modifier.fillMaxHeight().weight(1f),contentAlignment=Alignment.Center){
                            if(image!=null)Image(image.asImageBitmap(),"${index+1} / ${f.count}",Modifier.fillMaxSize(),contentScale=ContentScale.Fit,colorFilter=filter)
                        }
                    }
                }
            }
        }else{
            // 两个半页共用原图纹理，保留奇数宽度右侧的额外像素。
            val painter=remember(f.image,spread.half){
                val image=f.image.asImageBitmap()
                val mid=image.width/2
                val left=if(spread.half>0)mid else 0
                val right=if(spread.half<0 && mid>0)mid else image.width
                BitmapPainter(image,IntOffset(left,0),IntSize(right-left,image.height))
            }
            Image(painter,"${f.page+1} / ${f.count}",Modifier.fillMaxSize(),contentScale=ContentScale.Fit,colorFilter=filter)
        }
    }
}

@Composable
internal fun ComicChapterEnd(prefs:ReaderPreferences,hasNext:Boolean,next:()->Unit,back:()->Unit){
    val foreground=if(prefs.comicOptions.choice("readerBackground")=="white")androidx.compose.ui.graphics.Color.Black else androidx.compose.ui.graphics.Color.White
    Column(Modifier.fillMaxWidth().heightIn(min=240.dp).padding(20.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center){
        Text(prefs.tr(if(hasNext)"本章完" else "全部读完啦"),color=foreground,style=MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(16.dp))
        Button(onClick=if(hasNext)next else back){Text(prefs.tr(if(hasNext)"下一章" else "返回详情"))}
    }
}

@Composable
internal fun ComicProgressBar(page:Int,count:Int,ready:Boolean,prefs:ReaderPreferences,chapter:Int,chapterCount:Int,
    changeChapter:(Int)->Unit,seek:(Int)->Unit) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    val value=dragging ?: page.toFloat()
    BoxWithConstraints(Modifier.navigationBarsPadding().fillMaxWidth().padding(horizontal=12.dp)) {
        val compact=maxWidth.value/androidx.compose.ui.platform.LocalDensity.current.fontScale < 360f
        Column {
            if(compact)Text("${Math.round(value)+1} / $count",Modifier.align(Alignment.CenterHorizontally))
            Row(verticalAlignment=Alignment.CenterVertically){
                IconButton(onClick={changeChapter(-1)},enabled=chapter>0){
                    Icon(androidx.compose.ui.res.painterResource(R.drawable.previous_chapter),prefs.tr("上一章"))
                }
                if(!compact)Text((Math.round(value)+1).toString())
                Slider(value=value,onValueChange={dragging=it},modifier=Modifier.weight(1f),
                    valueRange=0f..(count-1).coerceAtLeast(1).toFloat(),enabled=count>1 && ready,
                    onValueChangeFinished={val at=Math.round(dragging ?: page.toFloat());dragging=null;seek(at)})
                if(!compact)Text(count.toString())
                IconButton(onClick={changeChapter(1)},enabled=chapter in 0 until chapterCount-1){
                    Icon(androidx.compose.ui.res.painterResource(R.drawable.next_chapter),prefs.tr("下一章"))
                }
            }
        }
    }
}
