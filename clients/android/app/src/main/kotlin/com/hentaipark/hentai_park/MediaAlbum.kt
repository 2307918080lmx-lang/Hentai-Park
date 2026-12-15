package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

@OptIn(ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable
internal fun MediaAlbum(store: ProgressStore, prefs: ReaderPreferences, source: String, title: String,
                        scopeJson: String, back: ()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val scopeData=remember(scopeJson) { JSONObject(scopeJson) }
    val reader=rememberSiteReader(prefs)
    var workId by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<JSONObject?>(null) }
    var works by remember { mutableStateOf(emptyList<JSONObject>()) }
    var page by remember { mutableIntStateOf(0) }
    var cursor by remember { mutableStateOf<String?>(null) }
    val cursors=remember { mutableSetOf<String>() }
    var more by remember { mutableStateOf(true) }
    var generation by remember { mutableIntStateOf(0) }
    var request by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var restart by remember { mutableStateOf(false) }
    var type by rememberSaveable { mutableStateOf("all") }
    var start by rememberSaveable { mutableStateOf<Long?>(null) }
    var end by rememberSaveable { mutableStateOf<Long?>(null) }
    var blocked by rememberSaveable { mutableStateOf(false) }
    var dates by rememberSaveable { mutableStateOf(false) }
    var columnsMenu by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val position=rememberLazyGridState()
    fun refresh() {
        generation++;more=true;restart=false;error=null;busy=true
        page=0;cursor=null;cursors.clear();works=emptyList()
        scope.launch { position.scrollToItem(0) }
    }
    LaunchedEffect(generation,request) {
        busy=true;error=null
        try {
            val args=JSONArray().put(scopeData).put(JSONObject().put("page",page+1).put("cursor",cursor ?: JSONObject.NULL))
            val result=reader.read(context,prefs.proxy){service,r->service.browse(source,BrowseMethod.SUBSCRIPTION_MEDIA,args.toString(),r)}
            val batch=readAlbumPage(JSONObject(result),scopeData)
            works=mergeAlbumWorks(works,batch.works)
            if(batch.next!=null && !cursors.add(batch.next)) {
                restart=true;more=false;error="分页链接无效"
            } else { page++;cursor=batch.next;more=batch.next!=null }
        } catch(e: CancellationException) { throw e }
        catch(e: IllegalArgumentException) { error="相册数据无效" }
        catch(e: org.json.JSONException) { error="相册数据无效" }
        catch(e: ClassCastException) { error="相册数据无效" }
        catch(e: Exception) { error=sourceMessage(e) }
        finally { busy=false }
    }
    var images by remember { mutableStateOf<SourceImages?>(null) }
    LaunchedEffect(source,prefs.proxy) {
        try {
            receiveHandle(context,prefs.proxy,{ service,r-> service.sourceImages(source,store,r) }) { images=it }
            awaitCancellation()
        } finally { images?.close();images=null }
    }
    val entries=remember(works,type,start,end,prefs.albumCollapsed,blocked,prefs.filterJson) {
        prefs.contentFilter().use { filter ->
            works.flatMap { work ->
                if(!blocked && prefs.hasBlockRules && filter.matchItem(source,work)!=null) return@flatMap emptyList()
                if(start!=null || end!=null) {
                    val day=albumDay(work.opt("date") as? String ?: "") ?: return@flatMap emptyList()
                    if(day<(start ?: Long.MIN_VALUE) || day>(end ?: Long.MAX_VALUE)) return@flatMap emptyList()
                }
                val media=work.getJSONArray("media").objects().filter { type=="all" || it.getString("type")==type }
                (if(prefs.albumCollapsed) media.take(1) else media).map { AlbumTile(work,it,media.size) }
            }
        }
    }
    val id=workId
    BackHandler { if(id!=null) { workId=null;selected=null } else back() }
    if(id!=null) {
        val seed=selected ?: works.find { it.getString("id")==id }
        Column {
            Box(Modifier.padding(start = ParkGap.iconEdge)) {
                ParkBackButton(prefs) { workId = null; selected = null }
            }
            key(id) { SiteBrowser(store,prefs,source,id,seed) { selected=it;workId=it.getString("id") } }
        }
        return
    }
    val allColumns=GridItemSpan(prefs.albumColumns)
    var autoPages by remember(type,start,end,blocked,generation) { mutableIntStateOf(0) }
    LaunchedEffect(position.isScrollInProgress) { if(position.isScrollInProgress) autoPages=0 }
    val nearEnd by remember { derivedStateOf {
        val layout=position.layoutInfo
        layout.totalItemsCount>0 && layout.visibleItemsInfo.lastOrNull()?.index==layout.totalItemsCount-1
    } }
    LaunchedEffect(nearEnd,more,busy,page,type,start,end,blocked) {
        if(nearEnd && more && !busy && error==null && autoPages<3) { autoPages++;busy=true;request++ }
    }
    fun persist(change:suspend ()->Unit) { scope.launch {
        try { change();saveFailed=false } catch(e: StorageException) { saveFailed=true }
    } }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.iconEdge), verticalAlignment=Alignment.CenterVertically) {
            ParkBackButton(prefs, onClick = back)
            ParkBarTitle(title + " · " + prefs.tr("相册"))
            IconButton(onClick = ::refresh) {
                Icon(androidx.compose.ui.res.painterResource(R.drawable.refresh_action), prefs.tr("刷新"))
            }
        }
        LazyVerticalGrid(GridCells.Fixed(prefs.albumColumns),state=position,contentPadding=PaddingValues(horizontal = ParkGap.page, vertical = 4.dp),
            horizontalArrangement=Arrangement.spacedBy(4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            item(span={allColumns}) { Column {
                FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    for((value,label) in listOf("all" to "全部","image" to "照片","video" to "视频")) {
                        ParkTab(prefs.tr(label), type == value) { type = value }
                    }
                    val formatter=remember { DateFormat.getDateInstance(DateFormat.SHORT).apply { timeZone=TimeZone.getTimeZone("UTC") } }
                    TextButton(onClick={dates=true}) {
                        Text(if(start!=null && end!=null) formatter.format(Date(start!!))+" – "+formatter.format(Date(end!!)) else prefs.tr("日期范围"))
                    }
                    if(start!=null) TextButton(onClick={start=null;end=null}) { Text(prefs.tr("清除日期")) }
                    Box {
                        fun count(n:Int)=prefs.tr("每行 {count} 个",mapOf("count" to n.toString()))
                        ParkMenuChip(count(prefs.albumColumns), false, { columnsMenu = true })
                        DropdownMenu(columnsMenu,{columnsMenu=false}) {
                            for(n in 1..6) DropdownMenuItem({Text(count(n))},{ columnsMenu=false;persist { prefs.changeAlbumColumns(n) } })
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(Modifier.fillMaxWidth().toggleable(prefs.albumCollapsed,role=Role.Switch,
                    onValueChange={ value -> persist {prefs.changeAlbumCollapsed(value)} }).padding(vertical=8.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(prefs.tr("收起同一作品的媒体"))
                        Text(prefs.tr("仅显示首个匹配媒体，叠层标记表示已收起"),style=MaterialTheme.typography.bodySmall)
                    }
                    Switch(prefs.albumCollapsed,null)
                }
                if(prefs.hasBlockRules) TextButton(onClick={blocked=!blocked}) {
                    Text(prefs.tr(if(blocked) "隐藏已屏蔽内容" else "显示已屏蔽内容"))
                }
                if(saveFailed) Text(prefs.tr("保存失败，请重试"))
            } }
            items(entries,key={JSONArray().put(it.work.getString("id")).put(it.media.getString("id")).toString()}) { entry ->
                val media=entry.media
                val kind=media.getString("type")
                val label=entry.work.optString("title").ifBlank { entry.work.optString("text") }
                val count=prefs.tr("已收起 {count} 项",mapOf("count" to entry.count.toString()))
                val name=label+", "+prefs.tr(if(kind=="video") "视频" else "照片")+
                    (if(prefs.albumCollapsed && entry.count>1) ", "+count else "")
                val preview=media.optString("preview").ifBlank { if(kind=="image") media.optString("url") else "" }
                val blurred=media.optBoolean("blurred") || entry.work.optBoolean("coverBlurred")
                Box(Modifier.aspectRatio(1f).clickable { selected=entry.work;workId=entry.work.getString("id") }
                    .semantics { contentDescription=name },contentAlignment=Alignment.Center) {
                    if(preview.startsWith("https://")) OnlinePicture(images,preview,name,prefs,cover=true,
                        sourceBlurred=blurred,modifier=Modifier.fillMaxSize())
                    else if(media.optJSONObject("previewResource")!=null) AlbumResourcePreview(store,prefs,source,
                        media.getJSONObject("previewResource"),name,blurred)
                    else Text(prefs.tr(if(kind=="video") "视频" else "照片"))
                    if(kind=="video") Surface(shape=MaterialTheme.shapes.large) { Icon(painterResource(R.drawable.play_action),null) }
                    if(media.optBoolean("previewOnly") || entry.work.optBoolean("locked")) Surface(Modifier.align(Alignment.BottomStart)) {
                        Icon(painterResource(R.drawable.locked_media),prefs.tr("公开预览，完整内容请到原站查看"),Modifier.size(18.dp))
                    }
                    if(prefs.albumCollapsed && entry.count>1) Surface(Modifier.align(Alignment.TopEnd)) { Text(entry.count.toString()) }
                }
            }
            item(span={allColumns}) { Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
                if(entries.isEmpty() && !busy && error==null) Text(prefs.tr("当前筛选下没有媒体"))
                error?.let { Text(prefs.tr(it)) }
                if(busy) CircularProgressIndicator()
                else if(more || restart || error!=null) OutlinedButton(onClick={
                    if(restart) refresh() else { busy=true;autoPages=0;request++ }
                }) { Text(prefs.tr(if(error==null) "加载更多" else "重试")) }
            } }
        }
    }
    if(dates) {
        val datesAllowed = remember { object : SelectableDates {
            private val latest = java.time.LocalDate.of(2100,1,1).toEpochDay() * 86_400_000L
            override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis in 0L..latest
        } }
        val picker=rememberDateRangePickerState(start,end,yearRange=1970..2100,selectableDates=datesAllowed)
        DatePickerDialog(onDismissRequest={dates=false},confirmButton={
            TextButton(enabled=picker.selectedEndDateMillis!=null,onClick={
                start=picker.selectedStartDateMillis;end=picker.selectedEndDateMillis;dates=false
            }) { Text(prefs.tr("确定")) }
        },dismissButton={TextButton(onClick={dates=false}) { Text(prefs.tr("取消")) }}) { DateRangePicker(picker) }
    }
}

@Composable
private fun AlbumResourcePreview(store: ProgressStore,prefs: ReaderPreferences,source: String,resource: JSONObject,
                                 title: String,blurred: Boolean) {
    val context=LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    var bitmap by remember(source,resource) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var failed by remember(source,resource) { mutableStateOf(false) }
    LaunchedEffect(source,resource,attempt) {
        failed=false
        try {
            bitmap=sourceCall(context,prefs.proxy) { s,r ->
                s.albumPreview(source,resource.toString(),store,r).use { asset ->
                    readPreviewBitmap(asset.path(),null) ?: run { asset.invalidate();throw java.io.IOException() }
                }
            }
        } catch(e: CancellationException) {throw e}
        catch(_: Exception) {failed=true}
    }
    val current=bitmap
    if(current!=null) CoverPicture(current,title,if(prefs.blurCovers) 14.dp else if(blurred) 6.dp else 0.dp)
    else if(failed) TextButton(onClick={attempt++}) { Text(prefs.tr("重试")) }
    else CircularProgressIndicator(Modifier.size(24.dp))
}
