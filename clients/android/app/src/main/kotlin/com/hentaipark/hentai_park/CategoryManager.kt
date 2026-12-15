package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.*
import uniffi.park_ffi.*

@Composable
internal fun OrderHandle(list: LazyListState, key: Any, enabled: Boolean, label: String,
                         moving: (Boolean) -> Unit = {}, width: Dp = 48.dp, compact: Boolean = false,
                         move: (Any) -> Unit) {
    var active by remember(key) { mutableStateOf(false) }
    var pointer by remember { mutableFloatStateOf(0f) }
    val latestMove by rememberUpdatedState(move)
    val latestMoving by rememberUpdatedState(moving)
    val container = LocalPinnableContainer.current
    DisposableEffect(active, container) {
        val pinned = if (active) container?.pin() else null
        onDispose { pinned?.release() }
    }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        while (isActive) {
            withFrameMillis { }
            val end = list.layoutInfo.viewportEndOffset
            val edge = end * .12f
            val delta = when {
                pointer < edge -> (pointer-edge).coerceAtLeast(-32f)
                pointer > end-edge -> (pointer-end+edge).coerceAtMost(32f)
                else -> 0f
            }
            if (delta != 0f) list.scrollBy(delta)
        }
    }
    val viewConfiguration = LocalViewConfiguration.current
    val handleConfiguration = remember(viewConfiguration, compact) {
        if (!compact) viewConfiguration else object : ViewConfiguration by viewConfiguration {
            override val minimumTouchTargetSize = DpSize(24.dp, 24.dp)
        }
    }
    val handleSize = if (compact) Modifier.size(24.dp) else Modifier.width(width).height(48.dp)
    CompositionLocalProvider(LocalViewConfiguration provides handleConfiguration) {
        Box(handleSize.pointerInput(key, enabled) {
            if (!enabled) return@pointerInput
            try {
                detectDragGestures(onDragStart = {
                    list.layoutInfo.visibleItemsInfo.firstOrNull { it.key==key }?.let {
                        pointer = it.offset + it.size / 2f
                        active = true
                        latestMoving(true)
                    }
                }, onDragEnd = {
                    val y = pointer.coerceIn(0f, (list.layoutInfo.viewportEndOffset - 1).coerceAtLeast(0).toFloat())
                    if (active) list.layoutInfo.visibleItemsInfo.firstOrNull { y>=it.offset && y<it.offset+it.size }?.let { latestMove(it.key) }
                    active = false
                    latestMoving(false)
                }, onDragCancel = { active = false; latestMoving(false) }) { change, delta ->
                    change.consume()
                    pointer += delta.y
                }
            } finally { if (active) { active = false; latestMoving(false) } }
        }, contentAlignment=Alignment.Center) { Icon(painterResource(R.drawable.drag_handle), label) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FavoriteCategories(store: ProgressStore, prefs: ReaderPreferences, source: String?, id: String?,
                                dismiss: () -> Unit, title: String = "设置分类", confirm: suspend (List<Long>) -> Unit) {
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<LibraryCategory>?>(null) }
    var selection by remember { mutableStateOf(emptySet<Long>()) }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var newName by rememberSaveable { mutableStateOf<String?>(null) }
    var createError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(source,id,attempt) {
        failed = false
        try {
            val current = withContext(Dispatchers.IO) { store.libraryCategories(source,id) }
            selection = current.filter { it.selected }.map { it.id }.toSet()
            rows = current
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: StorageException) { failed = true }
    }
    ModalBottomSheet(onDismissRequest = { if (!saving) dismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().heightIn(max = LocalConfiguration.current.screenHeightDp.dp * .7f).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(prefs.tr(title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(enabled = rows != null && !saving, onClick = { createError = null; newName = "" }) { Text(prefs.tr("新建")) }
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
            if (rows?.isEmpty()==true) item { Text(prefs.tr("还没有分类。不选择任何分类时作品会放在\"默认\"里。")) }
            items(rows.orEmpty(), key={it.id}) { row ->
                val selected = row.id in selection
                Row(Modifier.fillMaxWidth().toggleable(selected,enabled=!saving,role=Role.Checkbox) {
                    selection=if(it) selection+row.id else selection-row.id
                }.padding(vertical=8.dp), verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(selected,null);Text(row.name, Modifier.padding(start=12.dp))
                }
            }
            if(failed) item { Failure(if(rows==null) "加载失败" else "保存失败，请重试",prefs::tr) { attempt++ } }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(modifier = Modifier.weight(1f), enabled = !saving, onClick = dismiss) { Text(prefs.tr("取消")) }
                Button(modifier = Modifier.weight(1f), enabled=rows!=null && !saving,onClick={
            saving=true
            scope.launch {
                try {confirm(selection.toList())}
                catch(cancel: CancellationException) {throw cancel}
                catch(_:StorageException) {failed=true}
                finally {saving=false}
            }
                }) { Text(prefs.tr("确定")) }
            }
        }
    }
    newName?.let { name ->
        AlertDialog(onDismissRequest = { if (!saving) newName = null },
            title = { Text(prefs.tr("新建分类")) },
            text = { Column {
                OutlinedTextField(name, { newName = it; createError = null }, singleLine = true, enabled = !saving)
                createError?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
            } },
            dismissButton = { TextButton(enabled = !saving, onClick = { newName = null }) { Text(prefs.tr("取消")) } },
            confirmButton = { TextButton(enabled = !saving && name.isNotBlank(), onClick = {
                saving = true
                scope.launch {
                    try {
                        val categories = withContext(Dispatchers.IO) {
                            store.nameCategory(null, name)
                            store.libraryCategories(source, id)
                        }
                        rows = categories
                        categories.firstOrNull { it.name == name.trim() }?.let { selection = selection + it.id }
                        newName = null
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: StorageException.Conflict) { createError = "分类名称为空或已存在" }
                    catch (_: StorageException) { createError = "保存失败，请重试" }
                    finally { saving = false }
                }
            }) { Text(prefs.tr("确定")) } })
    }
}

@Composable
internal fun CategoryManager(store: ProgressStore, prefs: ReaderPreferences, leave: () -> Unit) {
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var rows by remember { mutableStateOf<List<LibraryCategory>?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<LibraryCategory?>(null) }
    var name by remember { mutableStateOf("") }
    var delete by remember { mutableStateOf<LibraryCategory?>(null) }
    val feedback = remember { SnackbarHostState() }
    LaunchedEffect(store,attempt) {
        error=null
        try { rows=withContext(Dispatchers.IO) { store.libraryCategories(null,null) } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: StorageException) { error="加载失败" }
    }
    fun write(action: () -> Unit) {
        if (busy) return
        busy=true
        scope.launch {
            try {
                rows=withContext(Dispatchers.IO) { action(); store.libraryCategories(null,null) }
                edit=false; delete=null; error=null
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: StorageException.Conflict) {
                if (edit) {
                    edit = false
                    scope.launch { feedback.showSnackbar(prefs.tr("分类名称为空或已存在")) }
                } else error = "保存失败，请重试"
            }
            catch (_: StorageException) { error="保存失败，请重试" }
            finally { busy=false }
        }
    }
    fun move(id: Long, destination: Long) {
        if (id==destination) return
        val ids=rows.orEmpty().map { it.id }.toMutableList()
        val to=ids.indexOf(destination)
        if (to<0 || !ids.remove(id)) return
        ids.add(to,id)
        write { store.reorderCategories(ids) }
    }
    fun begin(row: LibraryCategory?) { target=row; name=row?.name.orEmpty(); error=null; edit=true }
    fun confirmName() {
        val trimmed = name.trim()
        if (busy) return
        if (trimmed.isEmpty()) edit=false else write { store.nameCategory(target?.id, trimmed) }
    }
    BackHandler { if (!busy) leave() }
    Scaffold(modifier=Modifier.fillMaxSize().systemBarsPadding(), contentWindowInsets=WindowInsets(0),
        snackbarHost={SnackbarHost(feedback)},
        floatingActionButton={
            if (!rows.isNullOrEmpty()) ExtendedFloatingActionButton(onClick={if(!busy) begin(null)},
                containerColor=MaterialTheme.colorScheme.primary,contentColor=MaterialTheme.colorScheme.onPrimary,
                icon={Icon(painterResource(R.drawable.add_action),prefs.tr("新建分类"))},text={Text(prefs.tr("新建分类"))})
        }) { insets ->
      Column(Modifier.fillMaxSize().padding(insets)) {
        Row(Modifier.fillMaxWidth().heightIn(min=56.dp).padding(horizontal = ParkGap.iconEdge), verticalAlignment = Alignment.CenterVertically) {
            ParkBackButton(prefs, enabled = !busy, onClick = leave)
            ParkBarTitle(prefs.tr("分类"))
        }
        error?.takeUnless { edit || delete!=null }?.let { Failure(it,prefs::tr) { attempt++ } }
        if (rows?.isEmpty()==true) Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(start=24.dp,end=24.dp,top=64.dp,bottom=32.dp),contentAlignment=Alignment.TopCenter) {
          Column(Modifier.widthIn(max=400.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            val colors = MaterialTheme.colorScheme
            Box(Modifier.size(72.dp).background(colors.surfaceContainerHigh,CircleShape),contentAlignment=Alignment.Center) {
                Icon(painterResource(R.drawable.category_action),null,Modifier.size(32.dp),tint=colors.onSurfaceVariant)
            }
            Spacer(Modifier.height(16.dp))
            Text(prefs.tr("还没有分类"),style=MaterialTheme.typography.titleLarge,fontFamily=FontFamily.Serif,
                fontWeight=FontWeight.SemiBold,textAlign=TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(prefs.tr("分类用于整理收藏和下载；一部作品可以同时属于多个分类"),style=MaterialTheme.typography.bodyMedium,
                color=colors.onSurfaceVariant,textAlign=TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            Button(modifier=Modifier.heightIn(min=48.dp),enabled=!busy,onClick={begin(null)}) {
                Icon(painterResource(R.drawable.add_action),null,Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(prefs.tr("新建分类"))
            }
          }
        }
        LazyColumn(state=list, contentPadding=PaddingValues(top=8.dp,bottom=96.dp)) {
            itemsIndexed(rows.orEmpty(),key={_,row->row.id}) { index,row ->
                fun shift(offset: Int) { rows?.getOrNull(index+offset)?.let { move(row.id,it.id) } }
                Row(Modifier.fillMaxWidth().heightIn(min=72.dp).padding(horizontal=16.dp).semantics {
                    customActions = buildList {
                        if(!busy && index>0) add(CustomAccessibilityAction(prefs.tr("上移")) { shift(-1); true })
                        if(!busy && index+1<rows.orEmpty().size) add(CustomAccessibilityAction(prefs.tr("下移")) { shift(1); true })
                    }
                },verticalAlignment=Alignment.CenterVertically) {
                    val secondary=MaterialTheme.colorScheme.onSurfaceVariant
                    Icon(painterResource(R.drawable.category_action),null,tint=secondary)
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(row.name,style=MaterialTheme.typography.bodyMedium)
                        Text(prefs.tr("{value0} 部作品", mapOf("value0" to row.count.toString())),
                            style=MaterialTheme.typography.bodyMedium,color=secondary)
                    }
                    IconButton(enabled=!busy,onClick={begin(row)}) {
                        Icon(painterResource(R.drawable.edit_action),prefs.tr("重命名"))
                    }
                    IconButton(enabled=!busy,onClick={error=null;delete=row}) {
                        Icon(painterResource(R.drawable.delete_action),prefs.tr("删除"))
                    }
                    OrderHandle(list,row.id,!busy,prefs.tr("排序")+" "+row.name,width=40.dp) { id -> (id as? Long)?.let { move(row.id,it) } }
                }
                HorizontalDivider()
            }
        }
      }
    }
    if(edit) {
      val focus = remember { FocusRequester() }
      AlertDialog(onDismissRequest={if(!busy) edit=false},
        title={Text(prefs.tr(if(target==null) "新建分类" else "重命名分类"))},
        text={Column { OutlinedTextField(name,{name=it;error=null},modifier=Modifier.focusRequester(focus),singleLine=true,enabled=!busy,
            keyboardOptions=KeyboardOptions(imeAction=ImeAction.Done),keyboardActions=KeyboardActions(onDone={confirmName()}))
            LaunchedEffect(focus) { focus.requestFocus() }
            error?.let {Text(prefs.tr(it),color=MaterialTheme.colorScheme.error)} }},
        dismissButton={TextButton(enabled=!busy,onClick={edit=false;error=null}){Text(prefs.tr("取消"))}},
        confirmButton={TextButton(enabled=!busy,onClick=::confirmName){Text(prefs.tr("确定"))}})
    }
    delete?.let { row ->
        AlertDialog(onDismissRequest={if(!busy) delete=null},title={Text(prefs.tr("删除分类「{value0}」？",mapOf("value0" to row.name)))},
            text={Column { Text(prefs.tr("分类中的作品不会被取消收藏；不再属于任何分类的作品会出现在\"默认\"中。"))
                error?.let {Text(prefs.tr(it),color=MaterialTheme.colorScheme.error)} }},
            dismissButton={TextButton(enabled=!busy,onClick={delete=null;error=null}){Text(prefs.tr("取消"))}},
            confirmButton={TextButton(enabled=!busy,onClick={write {store.removeCategory(row.id)}}){Text(prefs.tr("删除"))}})
    }
}
