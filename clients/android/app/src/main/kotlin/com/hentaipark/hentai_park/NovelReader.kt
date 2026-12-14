package com.hentaipark.hentai_park

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.em
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.park_ffi.*

private val NovelTextMode.label: String get() = when (this) {
    NovelTextMode.ORIGINAL -> "显示原文"
    NovelTextMode.TRANSLATED -> "显示译文"
    NovelTextMode.BILINGUAL -> "双语对照"
}

internal fun String.safeOffset(position: Int): Int {
    val at = position.coerceIn(0, length)
    return if (at in 1 until length && this[at].isLowSurrogate()) at - 1 else at
}

internal fun novelPage(text: String, start: Int, end: Int, indent: Boolean, gap: Float): AnnotatedString {
    val content = text.substring(start, end)
    val result = AnnotatedString.Builder(content)
    var at=0
    while (at < content.length) {
        val newline=content.indexOf('\n', at)
        val until=if (newline<0) content.length else newline+1
        if (newline == at) {
            val height=gap.coerceAtLeast(.1f).sp
            result.addStyle(SpanStyle(fontSize=height), at, until)
            result.addStyle(ParagraphStyle(lineHeight=height), at, until)
        } else if (indent && (start+at==0 || text[start+at-1]=='\n')) {
            result.addStyle(ParagraphStyle(textIndent=TextIndent(firstLine=2.em)), at, until)
        }
        at=until
    }
    return result.toAnnotatedString()
}

@Composable
internal fun NovelReader(store: ProgressStore, work: LibraryWork, chapter: OfflineChapter,
                         prefs: ReaderPreferences, back: () -> Unit) {
    var activeId by rememberSaveable(work.source,work.workId,chapter.id) { mutableStateOf(chapter.id) }
    var selectedChapter by rememberSaveable(work.source,work.workId,chapter.id) { mutableStateOf(false) }
    var targetOffset by rememberSaveable(work.source,work.workId,chapter.id) { mutableStateOf<Int?>(null) }
    var translationMode by rememberSaveable(work.source,work.workId) { mutableStateOf<ChapterTranslationMode?>(null) }
    val active=work.chapters.firstOrNull { it.id==activeId } ?: chapter
    key(work.source,work.workId,active.id) {
        NovelChapter(store,work,active,prefs,back,selectedChapter,translationMode,{translationMode=it},targetOffset,{ targetOffset=null }) { id, offset ->
            targetOffset=offset
            activeId=id
            selectedChapter=true
        }
    }
}

@Composable
private fun NovelChapter(store: ProgressStore, work: LibraryWork, chapter: OfflineChapter,
                         prefs: ReaderPreferences, back: () -> Unit, selectedChapter: Boolean, translationMode: ChapterTranslationMode?,
                         setTranslationMode: (ChapterTranslationMode?) -> Unit, initialOffset: Int?, consumedOffset: () -> Unit,
                         changeChapter: (String, Int?) -> Unit) {
    val key = remember { ChapterKey(work.source,work.workId,chapter.id) }
    val request = remember { Request() }
    val scope = rememberCoroutineScope()
    var document by remember { mutableStateOf<NovelDocument?>(null) }
    var position by remember { mutableIntStateOf(0) }
    var mode by remember { mutableStateOf(NovelTextMode.ORIGINAL) }
    var displayCursor by remember(mode) { mutableStateOf<Int?>(null) }
    var updated by remember { mutableLongStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var accessProblem by remember(key) { mutableStateOf<SourceFailure?>(null) }
    var showNotes by remember { mutableStateOf(false) }
    var searchChapter by remember { mutableStateOf(false) }
    var contents by remember { mutableStateOf(false) }
    var seekChapter by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var typography by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val activity = androidx.activity.compose.LocalActivity.current
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view, prefs.novelKeepScreenOn) {
        val previous=view.keepScreenOn
        view.keepScreenOn=prefs.novelKeepScreenOn
        onDispose { view.keepScreenOn=previous }
    }
    DisposableEffect(activity, prefs.novelBrightness) {
        val window = activity?.window
        val previous = window?.attributes?.screenBrightness
        if (window != null) window.attributes = window.attributes.apply {
            screenBrightness = if (prefs.novelBrightness < 0f) -1f else prefs.novelBrightness
        }
        onDispose {
            if (window != null && previous != null) window.attributes = window.attributes.apply { screenBrightness = previous }
        }
    }
    DisposableEffect(activity,prefs.novelOrientation) {
        val previous=activity?.requestedOrientation
        activity?.requestedOrientation=when (prefs.novelOrientation) {
            "portrait" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        onDispose { if(previous!=null) activity.requestedOrientation=previous }
    }
    var speech by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(request) {
        onDispose { request.cancel(); request.close(); speech?.cancel() }
    }
    LaunchedEffect(retry) {
        accessProblem = null
        try {
            val (body, last) = withContext(Dispatchers.IO) {
                val locale = prefs.copy.locale()
                val body = if (work.downloaded) store.offlineNovel(key, locale, prefs.translateEngine)
                    else AndroidSources.get(context, prefs.proxy).novelChapter(store, key, locale, prefs.translateEngine, request)
                body to store.read(key)
            }
            document = body
            val history = work.historyPage.takeIf { work.historyChapter == chapter.id } ?: 0L
            position = body.text.safeOffset((initialOffset?.toLong() ?: last?.pageIndex ?: history).coerceIn(0,body.text.length.toLong()).toInt())
            updated = last?.pageUpdatedMs ?: 0L
            if ((selectedChapter || !work.downloaded && updated==0L) && !prefs.incognito) {
                val first = PageTurn(key, chapter.id, chapter.title, position.toLong(), body.text.length+1L, maxOf(updated+1,System.currentTimeMillis()))
                updated = withContext(Dispatchers.IO) { store.turnReaderPage(first,prefs.deleteAfterRead,request).pageUpdatedMs ?: 0L }
            }
            consumedOffset()
            error = null
        } catch (e: SourceFailure) { accessProblem = e; error = sourceMessage(e) }
        catch (e: StorageException) { error = storageMessage(e) }
    }
    val body = document
    val translated = chapterTranslation(store,prefs,body,position,translationMode)
    val passages = if (translationMode != null) translated.passages else body?.translation.orEmpty()
    val presentationMode = if (translationMode != null && mode == NovelTextMode.ORIGINAL) NovelTextMode.TRANSLATED else mode
    val display = remember(body,passages,presentationMode) { body?.let { NovelPresentation(it.text,passages,presentationMode) } }
    LaunchedEffect(display) { displayCursor=null }
    DisposableEffect(display) { onDispose { display?.close() } }
    val shown = remember(display) { display?.text().orEmpty() }
    val requestedCursor = displayCursor ?: display?.displayed(position) ?: 0
    var scrollCommand by remember { mutableIntStateOf(0) }
    var autoScroll by remember { mutableStateOf(false) }
    val scrollState = rememberLazyListState()
    val scrolling = prefs.novelMode == "scroll"
    val owner = activity as? androidx.lifecycle.LifecycleOwner
    DisposableEffect(owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) { autoScroll = false; speech?.cancel() }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    fun jump(target: Int, viewOffset: Int? = null, moveViewport: Boolean = true, followingSpeech: Boolean = false, after: () -> Unit = {}) {
        if (saving || body == null) return
        val offset = body.text.safeOffset(target)
        if (moveViewport) autoScroll = false
        if (position == offset) {
            displayCursor=viewOffset
            if (moveViewport) scrollCommand++
            after()
            return
        }
        if (!followingSpeech) speech?.cancel()
        saving = true
        scope.launch {
            try {
                val time = maxOf(updated + 1,System.currentTimeMillis())
                if (!prefs.incognito) withContext(Dispatchers.IO) {
                    store.turnReaderPage(PageTurn(key,chapter.id,chapter.title,offset.toLong(),body.text.length+1L,time),prefs.deleteAfterRead,request)
                }
                position = offset; displayCursor=viewOffset; updated = time; error = null
                if (moveViewport) scrollCommand++
                after()
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: StorageException) { error = "保存失败，请重试" }
            finally { saving = false }
        }
    }
    var notes by remember { mutableStateOf<List<NovelNote>>(emptyList()) }
    var draft by remember { mutableStateOf<NovelNote?>(null) }
    var originalTime by remember { mutableStateOf<Long?>(null) }
    var deleting by remember { mutableStateOf<NovelNote?>(null) }
    var selectedRange by remember(mode,requestedCursor) { mutableStateOf<IntRange?>(null) }
    var writingNote by remember { mutableStateOf(false) }
    LaunchedEffect(showNotes) {
        if (showNotes) try {
            notes=withContext(Dispatchers.IO) { store.novelWorkNotes(work.source,work.workId) }
        } catch (_: StorageException) { error="读取失败，请重试" }
    }
    fun newNote(first: Int, last: Int): NovelNote? {
        if (body==null || display==null) return null
        val start=body.text.safeOffset(display.source(first))
        val end=body.text.safeOffset(display.source(last)).coerceAtLeast(start)
        return NovelNote(java.util.UUID.randomUUID().toString(),work.source+":"+work.workId,
            chapter.id,start.toLong(),body.text.substring(start,end),"",System.currentTimeMillis())
    }
    fun writeNote(entry: NovelNote, expected: Long?, remove: Boolean) {
        if (writingNote) return
        writingNote=true
        scope.launch {
            try {
                val fresh=withContext(Dispatchers.IO) {
                    store.changeNovelNote(ChapterKey(work.source,work.workId,entry.chapterId),entry,expected,remove)
                    store.novelWorkNotes(work.source,work.workId)
                }
                notes=fresh
                draft=null
                deleting=null
                selectedRange=null
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: StorageException) { error="保存失败，请重试" }
            finally { writingNote=false }
        }
    }
    fun speak() {
        if (display == null || speech != null) return
        autoScroll = false
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val language = if (mode != NovelTextMode.ORIGINAL) prefs.copy.locale() else {
                    val item = withContext(Dispatchers.IO) { store.storedWork(work.source,work.workId) }
                    val stored = item?.let { org.json.JSONObject(it).optString("language") }.orEmpty()
                    if (stored.isNotBlank()) stored else if (work.source == "local") "en" else {
                        val manifest = sourceCall(context,prefs.proxy) { service,request -> service.sourceManifest(work.source,request) }
                        org.json.JSONObject(manifest).optString("language").ifBlank { "en" }
                    }
                }
                readNovelAloud(context,shown,requestedCursor,language,prefs.novelSpeechRate) { at ->
                    while (saving) delay(16)
                    jump(display.source(at),at,followingSpeech=true)
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { error = "朗读不可用，请检查系统语音引擎与语言包" }
            finally { speech = null }
        }
        speech = task
        task.start()
    }
    var controls by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(scrolling,options,showNotes,draft,selectedRange,contents,seekChapter,searchChapter,typography) {
        if (!scrolling || showNotes || draft!=null || selectedRange!=null || contents || seekChapter || searchChapter || typography) autoScroll=false
    }
    var toolbarHeight by remember { mutableIntStateOf(0) }
    val density=LocalDensity.current
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        if (!controls) Spacer(Modifier.height(with(density) { toolbarHeight.toDp() }))
        else Row(Modifier.fillMaxWidth().onSizeChanged { toolbarHeight=it.height }.padding(horizontal=16.dp), horizontalArrangement=Arrangement.SpaceBetween) {
            ParkBackButton(prefs, onClick = back)
            Spacer(Modifier.weight(1f))
            if (selectedRange!=null) TextButton(enabled=!writingNote,onClick={
                selectedRange?.let { range ->
                    originalTime=null
                    draft=newNote(range.first,range.last+1)
                }
            }) { Text(prefs.tr("添加标注")) }
            IconButton(onClick={ showNotes=true },enabled=body!=null) { Icon(painterResource(R.drawable.settings_read),prefs.tr("书签与标注")) }
            Box {
                IconButton(onClick={ options=true }) { Icon(painterResource(R.drawable.tune),prefs.tr("阅读设置")) }
                DropdownMenu(expanded=options,onDismissRequest={ options=false }) {
                    DropdownMenuItem(text={ Text(prefs.tr("添加书签")) },enabled=body!=null && !writingNote,onClick={
                        options=false
                        newNote(requestedCursor,shown.safeOffset(minOf(shown.length,requestedCursor+100)))?.let { writeNote(it,null,false) }
                    })
                    DropdownMenuItem(text={ Text(prefs.tr("目录")) },enabled=!saving && work.chapters.isNotEmpty(),onClick={
                        options=false
                        contents=true
                    })
                    DropdownMenuItem(text={ Text(prefs.tr("阅读进度")) }, enabled=body!=null, onClick={
                        options=false
                        seekChapter=true
                    })
                    DropdownMenuItem(text={ Text(prefs.tr("本章搜索")) }, enabled=body!=null, onClick={
                        options=false
                        searchChapter=true
                    })
                    DropdownMenuItem(text={ Text(prefs.tr("字体")) }, onClick={
                        options=false; typography=true
                    })
                    if (body != null) {
                        for (choice in ChapterTranslationMode.entries) DropdownMenuItem(text={Text(prefs.tr(choice.label))},onClick={
                            speech?.cancel();mode=NovelTextMode.TRANSLATED;options=false;setTranslationMode(choice)
                        })
                        if (translationMode==null && passages.isEmpty()) DropdownMenuItem(text={Text(prefs.tr("显示译文"))},onClick={
                            speech?.cancel();options=false;mode=NovelTextMode.TRANSLATED;setTranslationMode(ChapterTranslationMode.FULL)
                        })
                    }
                    if (passages.isNotEmpty() || translationMode!=null) for (choice in NovelTextMode.entries) {
                        if(choice!=presentationMode) DropdownMenuItem(text={Text(prefs.tr(choice.label))},onClick={
                            speech?.cancel(); mode=choice; options=false
                            if (choice==NovelTextMode.ORIGINAL) setTranslationMode(null)
                        })
                    }
                    for (delta in listOf(-2f,2f)) {
                        DropdownMenuItem(text={ Text(prefs.tr("字号")+" "+(if(delta>0) "+" else "−")) },onClick={
                            options=false
                            scope.launch { if(runCatching { prefs.resize(prefs.fontSize+delta) }.isFailure) error="保存失败，请重试" }
                        })
                    }
                    if (scrolling && body!=null) DropdownMenuItem(text={
                        Text(prefs.tr(if (autoScroll) "停止自动滚动" else "自动滚动"))
                    },onClick={ options=false; autoScroll=!autoScroll })
                    DropdownMenuItem(text={Text(prefs.tr(if (speech == null) "朗读" else "停止朗读"))},onClick={
                        options=false
                        val current=speech
                        if (current == null) speak() else current.cancel()
                    })
                }
            }
        }
        if (body != null && display != null) {
            if (translationMode != null && (translated.busy || translated.failed)) {
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    val label=if(translated.failed) "翻译或保存失败，已保留原文和已译内容" else if(translationMode==ChapterTranslationMode.FULL)
                        "正在翻译全文（{done}/{total}）" else "正在翻译阅读位置附近的内容（{done}/{total}）"
                    Text(prefs.tr(label,mapOf("done" to translated.passages.size.toString(),"total" to translated.total.toString())),Modifier.weight(1f))
                    if (translated.failed) TextButton(onClick=translated.retry){Text(prefs.tr("重试"))}
                    TextButton(onClick={mode=NovelTextMode.ORIGINAL;setTranslationMode(null)}) {Text(prefs.tr("显示原文"))}
                }
            }
            Text(body.title.ifBlank { chapter.title },Modifier.padding(horizontal=prefs.novelMargin.dp),style=MaterialTheme.typography.titleMedium)
            val palette=when (prefs.novelTheme) {
                "system" -> MaterialTheme.colorScheme.surface to MaterialTheme.colorScheme.onSurface
                "dark" -> Color(0xFF191919) to Color(0xFFBCB7AD)
                "green" -> Color(0xFFCCE2CB) to Color(0xFF243429)
                "white" -> Color.White to Color(0xFF252525)
                else -> Color(0xFFF2E8D3) to Color(0xFF3E352B)
            }
            BoxWithConstraints(Modifier.fillMaxSize().background(palette.first).drawWithContent {
                drawContent()
                if(prefs.novelDim>0f) drawRect(Color.Black.copy(alpha=prefs.novelDim))
            }.padding(top=12.dp)
                .padding(horizontal=prefs.novelMargin.dp)) {
                val measurer = rememberTextMeasurer()
                val density = LocalDensity.current
                val fontResolver = LocalFontFamilyResolver.current
                val direction = LocalLayoutDirection.current
                val style = TextStyle(color=palette.second,fontSize=prefs.fontSize.sp,lineHeight=(prefs.fontSize*prefs.novelLineHeight).sp,
                    fontFamily=when (prefs.novelFont) {
                        "monospace" -> FontFamily.Monospace
                        "system" -> FontFamily.Default
                        else -> FontFamily.Serif
                    }, fontWeight=if (prefs.novelBold) FontWeight.Bold else FontWeight.Normal,
                    letterSpacing=prefs.novelLetterSpacing.sp, textDirection=TextDirection.Content,
                    textAlign=if (prefs.novelJustify) TextAlign.Justify else TextAlign.Start)
                val width = with(density) { maxWidth.roundToPx().coerceAtLeast(1) }
                var footerHeight by remember { mutableIntStateOf(0) }
                var statusHeight by remember(prefs.novelShowStatus) { mutableIntStateOf(0) }
                val height = with(density) { (maxHeight.roundToPx()-footerHeight-statusHeight).coerceAtLeast(1) }
                val indent=prefs.novelIndent
                val gap=prefs.novelParagraphGap
                fun previousStart(at: Int): Int {
                    val from=shown.safeOffset(maxOf(0,at-16000))
                    val layout=measurer.measure(novelPage(shown,from,at,indent,gap),style,
                        constraints=Constraints(maxWidth=width))
                    val first=layout.getLineForVerticalPosition(maxOf(0,layout.size.height-height).toFloat())
                    for (line in first until layout.lineCount) {
                        val start=from+layout.getLineStart(line)
                        val page=measurer.measure(novelPage(shown,start,at,indent,gap),style,
                            constraints=Constraints(maxWidth=width))
                        if (page.size.height<=height || line==layout.lineCount-1) return start
                    }
                    return from
                }
                fun pageEnd(start: Int, engine: TextMeasurer): Int {
                    val cap=shown.safeOffset(minOf(shown.length,start+16000))
                    var until=shown.safeOffset(minOf(cap,start+512))
                    while (until>start) {
                        val layout=engine.measure(novelPage(shown,start,until,indent,gap),style,constraints=Constraints(maxWidth=width))
                        if (layout.size.height>height || until==cap) {
                            val line=layout.getLineForVerticalPosition((height-1).toFloat())
                            val last=if (line>0 && layout.getLineBottom(line)>height) line-1 else line
                            return shown.safeOffset(start+layout.getLineEnd(last))
                        }
                        until=shown.safeOffset(minOf(cap,start+2*(until-start)))
                    }
                    return start
                }
                val cursor=remember(requestedCursor,shown,style,width,height,indent,gap,scrolling,measurer) {
                    if (scrolling) return@remember requestedCursor
                    if (requestedCursor==shown.length && shown.isNotEmpty()) previousStart(requestedCursor) else requestedCursor
                }
                val end = remember(shown,cursor,requestedCursor,style,width,height,indent,gap,scrolling,measurer) {
                    if (scrolling) return@remember cursor
                    if (requestedCursor==shown.length) return@remember shown.length
                    pageEnd(cursor,measurer)
                }
                val pageStarts by produceState<List<Int>>(emptyList(),shown,style,width,height,indent,gap,scrolling,prefs.novelShowStatus,measurer) {
                    value=emptyList()
                    if (scrolling || !prefs.novelShowStatus) return@produceState
                    // 先展示当前页。全章页码在后台单独测量，避免争用当前页的布局缓存。
                    value=withContext(Dispatchers.Default) {
                        val engine=TextMeasurer(fontResolver,density,direction,cacheSize=0)
                        val starts=mutableListOf(0)
                        var at=0
                        while (at<shown.length) {
                            ensureActive()
                            val next=pageEnd(at,engine)
                            if (next<=at) break
                            at=next
                            if (at<shown.length) starts.add(at)
                        }
                        starts
                    }
                }
                fun volumeTurn(forward: Boolean) {
                    if (saving) return
                    if (scrolling && (if (forward) scrollState.canScrollForward else scrollState.canScrollBackward)) {
                        autoScroll = false
                        val distance = height * .9f * if (forward) 1 else -1
                        scope.launch { if (prefs.novelAnimate) scrollState.animateScrollBy(distance) else scrollState.scrollBy(distance) }
                        return
                    }
                    if (!scrolling && forward && end < shown.length) {
                        jump(display.source(end),end)
                    } else if (!scrolling && !forward && cursor > 0) {
                        val target = previousStart(cursor)
                        jump(display.source(target),target)
                    } else {
                        val index = work.chapters.indexOfFirst { it.id == chapter.id }
                        val adjacent = work.chapters.getOrNull(index + if (forward) 1 else -1)
                        if (forward) jump(body.text.length,shown.length) { adjacent?.let { changeChapter(it.id,0) } }
                        else adjacent?.let { changeChapter(it.id,Int.MAX_VALUE) }
                    }
                }
                val handleKey by rememberUpdatedState<(Int) -> Boolean> { keyCode ->
                    when (keyCode) {
                        android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> { volumeTurn(true); true }
                        android.view.KeyEvent.KEYCODE_VOLUME_UP -> { volumeTurn(false); true }
                        else -> false
                    }
                }
                if (prefs.novelVolumeKeys && !options && !typography && !showNotes && draft == null && deleting == null
                    && !searchChapter && !seekChapter && !contents && selectedRange == null) {
                    val host = activity as? MainActivity
                    DisposableEffect(host) {
                        val onKey: (Int) -> Boolean = { handleKey(it) }
                        host?.readerKey = onKey
                        onDispose { if (host?.readerKey === onKey) host.readerKey = null }
                    }
                }
                Column(Modifier.fillMaxSize()) {
                    val onTap by rememberUpdatedState<(Float)->Unit> { fraction ->
                        when {
                            selectedRange != null -> Unit
                            prefs.novelTapToPage && fraction < .25f -> volumeTurn(false)
                            prefs.novelTapToPage && fraction > .75f -> volumeTurn(true)
                            else -> controls = !controls
                        }
                    }
                    val readingArea=Modifier.fillMaxWidth().weight(1f).pointerInput(Unit) {
                        awaitEachGesture {
                            val first=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                            var moved=false
                            do {
                                val event=awaitPointerEvent(PointerEventPass.Initial)
                                val point=event.changes.firstOrNull { it.id==first.id } ?: break
                                if (event.changes.size!=1 || (point.position-first.position).getDistance()>viewConfiguration.touchSlop) moved=true
                                if (!point.pressed && !moved && point.uptimeMillis-first.uptimeMillis<viewConfiguration.longPressTimeoutMillis) {
                                    onTap(point.position.x/size.width.coerceAtLeast(1))
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    }
                    if (scrolling) NovelScrollContent(shown,requestedCursor,scrollCommand,scrollState,style,width,
                        indent,gap,autoScroll,prefs.novelAutoScroll,{ autoScroll=false },{ at ->
                            jump(display.source(at),at,moveViewport=false)
                        },{ selection ->
                            selectedRange=selection
                            if (selection!=null) { controls=true; autoScroll=false }
                        },readingArea)
                    else key(shown) { AnimatedContent(targetState=cursor to end,modifier=readingArea,transitionSpec={
                        if (!prefs.novelAnimate || initialState.first==targetState.first) {
                            EnterTransition.None togetherWith ExitTransition.None
                        } else {
                            val sign=if (targetState.first>initialState.first) 1 else -1
                            slideInHorizontally(tween(220)) { sign*it } togetherWith slideOutHorizontally(tween(220)) { -sign*it }
                        }
                    },label="NovelPage") { (start,finish) ->
                        val page=remember(shown,start,finish,indent,gap) { novelPage(shown,start,finish,indent,gap) }
                        var field by remember(page,start) { mutableStateOf(TextFieldValue(page)) }
                        BasicTextField(value=field,onValueChange={ value ->
                            field=value
                            val selection=value.selection
                            selectedRange=if (selection.collapsed) null else start+selection.min until start+selection.max
                            if (selectedRange!=null) controls=true
                        },readOnly=true,textStyle=style,modifier=Modifier.fillMaxSize())
                    } }
                    if (prefs.novelShowStatus) {
                        val percent=java.text.NumberFormat.getPercentInstance().format(position.toDouble()/body.text.length.coerceAtLeast(1))
                        val pageIndex=pageStarts.binarySearch(cursor)
                        val progress=if (!scrolling && pageStarts.isNotEmpty()) {
                            val number=if (pageIndex>=0) pageIndex+1 else (-pageIndex-1).coerceIn(1,pageStarts.size)
                            "$number/${pageStarts.size} · $percent"
                        } else percent
                        Text(listOfNotNull(prefs.tr("离线阅读").takeIf { work.downloaded },chapter.title,progress).joinToString(" · "),
                            Modifier.fillMaxWidth().onSizeChanged { statusHeight=it.height },color=palette.second,style=MaterialTheme.typography.labelSmall,maxLines=1,
                            overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    if (!controls) Spacer(Modifier.height(with(density) { footerHeight.toDp() }))
                    else Row(Modifier.fillMaxWidth().onSizeChanged { footerHeight=it.height }, horizontalArrangement=Arrangement.SpaceBetween) {
                        TextButton(enabled=(if (scrolling) scrollState.canScrollBackward else cursor>0) && !saving,onClick={
                            volumeTurn(false)
                        }) { Text(prefs.tr("上一页")) }
                        if ((if (scrolling) !scrollState.canScrollForward else end>=shown.length) && position<body.text.length) {
                            TextButton(enabled=!saving,onClick={jump(body.text.length,shown.length)}) { Text(prefs.tr("标记本章已读")) }
                        } else {
                            TextButton(enabled=(if (scrolling) scrollState.canScrollForward else end<shown.length) && !saving,onClick={volumeTurn(true)}) { Text(prefs.tr("下一页")) }
                        }
                    }
                }
            }
        } else if (error == null) CircularProgressIndicator()
    }
    if (typography) NovelTypography(prefs, { typography=false }, { error="保存失败，请重试" })
    if (contents) NovelContents(work.chapters,chapter.id,prefs,{ contents=false }) { id ->
        contents=false
        if (chapter.id!=id) changeChapter(id,null)
    }
    if (seekChapter && body!=null) {
        var fraction by remember { mutableFloatStateOf(position.toFloat()/body.text.length.coerceAtLeast(1)) }
        AlertDialog(onDismissRequest={ seekChapter=false },title={ Text(prefs.tr("阅读进度")) },text={
            Column {
                Text(java.text.NumberFormat.getPercentInstance().format(fraction.toDouble()))
                Slider(value=fraction,onValueChange={ fraction=it },modifier=Modifier.semantics { contentDescription=prefs.tr("阅读进度") })
            }
        },confirmButton={ TextButton(onClick={
            seekChapter=false
            jump((fraction*body.text.length).roundToInt())
        }) { Text(prefs.tr("跳转")) } },dismissButton={
            TextButton(onClick={ seekChapter=false }) { Text(prefs.tr("取消")) }
        })
    }
    if (searchChapter && body!=null) {
        val searched = remember { NovelPresentation(body.text,passages,presentationMode) }
        DisposableEffect(searched) { onDispose { searched.close() } }
        ChapterSearch(remember(searched){searched.text()},prefs,{ searchChapter=false }) { offset ->
            val anchor = searched.source(offset)
            searchChapter=false
            jump(anchor)
        }
    }
    if (showNotes && body!=null && draft==null && deleting==null) {
        AlertDialog(onDismissRequest={showNotes=false},title={Text(prefs.tr("书签与标注"))},
            text={LazyColumn {
                if(notes.isEmpty()) item { Text(prefs.tr("暂无书签与标注")) }
                items(notes,key={it.id}) { entry ->
                    Column {
                        TextButton(onClick={
                            val target=work.chapters.firstOrNull { it.id==entry.chapterId }
                            if (entry.chapterId==chapter.id) {
                                showNotes=false
                                jump(body.text.safeOffset(entry.offset.coerceAtMost(body.text.length.toLong()).toInt()))
                            } else if(target!=null) {
                                showNotes=false
                                changeChapter(target.id,entry.offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                            } else error="章节已不在当前目录中"
                        }) { Column { Text(entry.quote); if(entry.note.isNotBlank()) Text(entry.note) } }
                        Row {
                            TextButton(onClick={originalTime=entry.time; draft=entry}) {Text(prefs.tr("编辑标注"))}
                            TextButton(onClick={deleting=entry}) {Text(prefs.tr("删除"))}
                        }
                    }
                }
            }},confirmButton={TextButton(onClick={showNotes=false}) {Text(prefs.tr("返回"))}})
    }
    draft?.let { entry ->
        var value by remember(entry.id) { mutableStateOf(entry.note) }
        AlertDialog(onDismissRequest={if(!writingNote) draft=null},title={Text(prefs.tr(if(originalTime==null) "添加标注" else "编辑标注"))},
            text={Column {
                Text(entry.quote,maxLines=3,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                OutlinedTextField(value=value,onValueChange={value=it},label={Text(prefs.tr("备注"))})
            }},
            confirmButton={TextButton(enabled=!writingNote,onClick={
                writeNote(entry.copy(note=value,time=maxOf(System.currentTimeMillis(),entry.time+1)),originalTime,false)
            }) {Text(prefs.tr("保存"))}},dismissButton={TextButton(enabled=!writingNote,onClick={draft=null}) {Text(prefs.tr("取消"))}})
    }
    deleting?.let { entry -> AlertDialog(onDismissRequest={if(!writingNote) deleting=null},
        title={Text(prefs.tr("删除"))},text={Text(entry.quote,maxLines=3)},
        confirmButton={TextButton(enabled=!writingNote,onClick={writeNote(entry,entry.time,true)}) {Text(prefs.tr("删除"))}},
        dismissButton={TextButton(enabled=!writingNote,onClick={deleting=null}) {Text(prefs.tr("取消"))}}) }
    error?.let { message ->
        if (body == null && accessProblem is SourceFailure.ConfirmationRequired) {
            AlertDialog(onDismissRequest = back,
                text = { SourceRetry(work.source,prefs,accessProblem,message) { error=null; retry++ } },
                confirmButton = { TextButton(onClick=back) { Text(prefs.tr("返回")) } })
        } else AlertDialog(onDismissRequest={ if (body!=null) error=null },
        text={Text(prefs.tr(message))}, confirmButton={TextButton(onClick={error=null; if(body==null) retry++}) {
            Text(prefs.tr(if(body==null) "重试" else "确定"))
        }},dismissButton={if(body==null) TextButton(onClick=back) { Text(prefs.tr("返回")) }}) }
}

@Composable
private fun NovelContents(chapters: List<OfflineChapter>, active: String, prefs: ReaderPreferences, close: () -> Unit, choose: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    var descending by remember { mutableStateOf(false) }
    val visible=remember(chapters,query,descending) {
        val hits=chapters.filter { it.title.contains(query,ignoreCase=true) }
        if (descending) hits.asReversed() else hits
    }
    val index=chapters.indexOfFirst { it.id==active }
    AlertDialog(onDismissRequest=close,title={ Text(prefs.tr("目录")) },text={
        Column {
            ParkSearchInput(query, { query = it }, prefs.tr("搜索章节"))
            ParkTool(prefs.tr(if(descending) "正序" else "倒序"), R.drawable.swap_vertical) { descending = !descending }
            LazyColumn(Modifier.heightIn(max=300.dp)) {
                items(visible,key={ it.id }) { item ->
                    TextButton(onClick={ choose(item.id) }) { Text(item.title) }
                }
            }
            Row {
                TextButton(enabled=index>0,onClick={ choose(chapters[index-1].id) }) { Text(prefs.tr("上一章")) }
                TextButton(enabled=index>=0 && index<chapters.lastIndex,onClick={ choose(chapters[index+1].id) }) { Text(prefs.tr("下一章")) }
            }
        }
    },confirmButton={ TextButton(onClick=close) { Text(prefs.tr("返回")) } })
}

@Composable
private fun ChapterSearch(text: String, prefs: ReaderPreferences, close: () -> Unit, choose: (Int) -> Unit) {
    var query by remember(text) { mutableStateOf("") }
    val matches=remember(text,query) {
        buildList {
            if (query.isNotBlank()) {
                var start=0
                while (size<500) {
                    val found=text.indexOf(query,start,ignoreCase=true)
                    if (found<0) break
                    add(found)
                    start=found+query.length
                }
            }
        }
    }
    AlertDialog(onDismissRequest=close,title={ Text(prefs.tr("本章搜索")) },text={
        Column {
            ParkSearchInput(query, { query = it }, prefs.tr("搜索正文"))
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=360.dp)) {
                items(matches,key={ it }) { offset ->
                    val start=text.safeOffset(maxOf(0,offset-24))
                    val end=text.safeOffset(minOf(text.length,offset+query.length+70))
                    TextButton(onClick={ choose(offset) },modifier=Modifier.fillMaxWidth()) {
                        Text(text.substring(start,end),maxLines=3,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
            }
        }
    },confirmButton={ TextButton(onClick=close) { Text(prefs.tr("返回")) } })
}

@Composable
private fun NovelTypography(prefs: ReaderPreferences, close: () -> Unit, failed: () -> Unit) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    fun change(write: suspend () -> Unit) {
        if (saving) return
        saving=true
        scope.launch {
            try { write() }
            catch (e: CancellationException) { throw e }
            catch (e: StorageException) { failed() }
            finally { saving=false }
        }
    }
    AlertDialog(onDismissRequest={ if (!saving) close() }, title={ Text(prefs.tr("阅读设置")) },
        text={ Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(8.dp)) {
            SettingChoice(prefs.tr("字体"),prefs.novelFont,mapOf("system" to prefs.tr("系统字体"),
                "serif" to prefs.tr("衬线字体"),"monospace" to prefs.tr("等宽字体")),!saving) {
                change { prefs.setNovelFamily(it) }
            }
            TypographySlider(prefs.tr("字号"),prefs.fontSize,12f..42f,29,!saving) { change { prefs.resize(it) } }
            TypographySlider(prefs.tr("行距"),prefs.novelLineHeight,1.2f..2.8f,0,!saving) { change { prefs.setNovelLineHeight(it) } }
            TypographySlider(prefs.tr("字距"),prefs.novelLetterSpacing,0f..4f,0,!saving) { change { prefs.setNovelLetterSpacing(it) } }
            TypographySlider(prefs.tr("页边距"),prefs.novelMargin,8f..48f,39,!saving) { change { prefs.setNovelMargin(it) } }
            PrivacyChoice(prefs.tr("粗体"),"",prefs.novelBold,!saving) { change { prefs.setNovelWeight(it) } }
            PrivacyChoice(prefs.tr("两端对齐"),"",prefs.novelJustify,!saving) { change { prefs.setNovelAlignment(it) } }
            TypographySlider(prefs.tr("段间距"),prefs.novelParagraphGap,0f..36f,35,!saving) { change { prefs.changeNovelGap(it) } }
            PrivacyChoice(prefs.tr("首行缩进"),"",prefs.novelIndent,!saving) { change { prefs.changeNovelIndent(it) } }
            SettingChoice(prefs.tr("阅读主题"),prefs.novelTheme,mapOf("paper" to prefs.tr("纸张"),"white" to prefs.tr("白色"),
                "green" to prefs.tr("护眼绿"),"dark" to prefs.tr("夜间"),"system" to prefs.tr("跟随系统")),!saving) {
                change { prefs.changeNovelTheme(it) }
            }
            TypographySlider(prefs.tr("亮度遮罩"),prefs.novelDim,0f..0.7f,0,!saving) { change { prefs.changeNovelDim(it) } }
            PrivacyChoice(prefs.tr("亮度跟随系统"),"",prefs.novelBrightness < 0f,!saving) {
                change { prefs.changeNovelBrightness(if (it) -1f else .5f) }
            }
            if (prefs.novelBrightness >= 0f) {
                TypographySlider(prefs.tr("亮度"),prefs.novelBrightness,0f..1f,0,!saving) { change { prefs.changeNovelBrightness(it) } }
            }
            SettingChoice(prefs.tr("阅读模式"),prefs.novelMode,mapOf("scroll" to prefs.tr("上下滚动"),
                "paged" to prefs.tr("左右翻页")),!saving) { change { prefs.changeNovelMode(it) } }
            TypographySlider(prefs.tr("自动滚动速度"),prefs.novelAutoScroll,10f..100f,89,!saving) { change { prefs.changeNovelAutoScroll(it) } }
            TypographySlider(prefs.tr("朗读速度"),prefs.novelSpeechRate,.2f.. .8f,0,!saving) { change { prefs.changeNovelSpeechRate(it) } }
            PrivacyChoice(prefs.tr("显示阅读状态"),"",prefs.novelShowStatus,!saving) { change { prefs.changeNovelShowStatus(it) } }
            PrivacyChoice(prefs.tr("点击翻页"),"",prefs.novelTapToPage,!saving) { change { prefs.changeNovelTapToPage(it) } }
            PrivacyChoice(prefs.tr("翻页动画"),"",prefs.novelAnimate,!saving) { change { prefs.changeNovelAnimate(it) } }
            PrivacyChoice(prefs.tr("音量键翻页"),"",prefs.novelVolumeKeys,!saving) { change { prefs.changeNovelVolumeKeys(it) } }
            PrivacyChoice(prefs.tr("保持屏幕常亮"),"",prefs.novelKeepScreenOn,!saving) { change { prefs.changeNovelKeepScreenOn(it) } }
            SettingChoice(prefs.tr("屏幕方向"),prefs.novelOrientation,mapOf("auto" to prefs.tr("自动"),
                "portrait" to prefs.tr("竖屏"),"landscape" to prefs.tr("横屏")),!saving) { change { prefs.changeNovelOrientation(it) } }
        } }, confirmButton={ TextButton(enabled=!saving,onClick=close) { Text(prefs.tr("完成")) } })
}

@Composable
private fun TypographySlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>,
                             steps: Int, enabled: Boolean, change: (Float) -> Unit) {
    var draft by remember(value) { mutableFloatStateOf(value) }
    Text(label + " · " + java.text.DecimalFormat("0.##").format(draft))
    Slider(value=draft, onValueChange={ draft=it }, onValueChangeFinished={ change(draft) },
        valueRange=range, steps=steps, enabled=enabled, modifier=Modifier.semantics { contentDescription=label })
}
