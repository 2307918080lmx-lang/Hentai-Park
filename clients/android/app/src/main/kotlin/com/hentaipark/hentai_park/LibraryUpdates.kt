package com.hentaipark.hentai_park

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.ChapterKey
import uniffi.park_ffi.OfflineChapter
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

internal fun ReaderPreferences.updateOutcome(result:JSONObject):String {
    val failed=result.optInt("failed")
    val suffix=if(failed==0)"" else tr("（{value0} 部检查失败）",mapOf("value0" to failed.toString()))
    return when {
        result.optBoolean("busy")->tr("正在检查书库更新")
        result.optInt("chapters")==0->tr("没有新章节{value0}",mapOf("value0" to suffix))
        else->tr("{value0} 部作品有 {value1} 个新章节",mapOf("value0" to result.optInt("updated").toString(),"value1" to result.optInt("chapters").toString()))+suffix
    }
}

internal fun defaultDownloadDirectory(context: Context): File =
    File(context.getExternalFilesDir(null) ?: context.filesDir, "downloads")

internal fun downloadDirectory(context: Context, configured: String): String =
    configured.ifBlank { defaultDownloadDirectory(context).path }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryUpdates(store:ProgressStore,prefs:ReaderPreferences,changed:()->Unit,open:(String,String)->Unit,
                            shelfChapter:((String,String,String)->Unit)?=null,subscriptions:(()->Unit)?=null,back:()->Unit) {
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var category by rememberSaveable {mutableStateOf<Long?>(null)}
    var revision by remember {mutableIntStateOf(0)}
    var data by remember {mutableStateOf<JSONObject?>(null)}
    var error by remember {mutableStateOf(false)}
    var result by remember(category){mutableStateOf<JSONObject?>(null)}
    var job by remember {mutableStateOf<Job?>(null)}
    var options by rememberSaveable {mutableStateOf(false)}
    val working=job!=null
    var selected by remember(category) { mutableStateOf(emptySet<ChapterKey>()) }
    var readFailed by remember { mutableStateOf(false) }
    var lastCheck by remember { mutableLongStateOf(0) }
    var translation by rememberSaveable { mutableStateOf(PageTranslation.Default) }
    var editing by remember { mutableStateOf(false) }
    var editError by remember { mutableStateOf(false) }
    val entries = remember(data) { data?.optJSONArray("items").objects() }
    val dateFormat=remember(prefs.language) {
        val locale=prefs.language.takeIf { it.isNotBlank() }?.let(Locale::forLanguageTag) ?: Locale.getDefault()
        DateFormat.getDateInstance(DateFormat.MEDIUM,locale)
    }
    fun key(row: JSONObject) = ChapterKey(row.getString("source"), row.getString("id"), row.getString("chapter"))
    fun toggle(row: JSONObject) {
        val id=key(row)
        selected=if (id in selected) selected-id else selected+id
    }
    fun edit(rows: List<JSONObject>, read: Boolean?) {
        if (editing || rows.isEmpty()) return
        editing=true
        scope.launch {
            try {
                editError=false
                if (read==null) {
                    val missing=rows.filter { it.isNull("media") || it.optString("media").isBlank() }.map { it.getString("source") }.distinct()
                    val kinds=if(missing.isEmpty()) emptyMap() else sourceCall(context,prefs.proxy) { service, request ->
                        service.librarySourceKinds(missing,request)
                    }
                    withContext(Dispatchers.IO) {
                        store.enqueueFavoriteUpdates(rows.map(::key),kinds,downloadDirectory(context,prefs.downloadDirectory))
                    }
                    DownloadChanges.notifyQueued()
                    selected=selected-rows.map(::key).toSet()
                    android.widget.Toast.makeText(context,prefs.tr("已加入下载队列"),android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    for ((work,chapters) in rows.groupBy { it.getString("source") to it.getString("id") }) {
                        withContext(Dispatchers.IO) { store.markChaptersRead(work.first,work.second,
                            chapters.map { OfflineChapter(it.getString("chapter"),it.getString("label")) },read)
                            if(read && prefs.deleteAfterRead) store.deleteFinishedDownloads(work.first,work.second,chapters.map { it.getString("chapter") }) }
                        selected=selected-chapters.map(::key).toSet()
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { editError=true }
            finally { editing=false;revision++;changed() }
        }
    }
    BackHandler { if (selected.isNotEmpty()) selected=emptySet() else back() }
    LaunchedEffect(category,revision) {
        try {
            val (next,checked)=withContext(Dispatchers.IO){JSONObject(store.favoriteUpdates(category)) to prefs.lastLibraryCheck()}
            selected=selected.intersect(next.optJSONArray("items").objects().map(::key).toSet())
            data=next;lastCheck=checked;readFailed=false
        } catch(e:CancellationException){throw e}catch(_:Exception){readFailed=true}
    }
    fun check(){
        if(working)return
        job=scope.launch {
            error=false;result=null
            try{
                result=JSONObject(sourceCall(context,prefs.proxy){s,r->s.checkFavorites(store,category,downloadDirectory(context,prefs.downloadDirectory),true,r)})
                result?.let { deliverLibraryUpdates(context,it) }
            }catch(e:CancellationException){throw e}catch(_:Exception){error=true}
            finally{job=null;revision++;changed()}
        }
    }
    Column(if (shelfChapter==null) Modifier.fillMaxSize().systemBarsPadding() else Modifier.fillMaxSize()){
        Row(Modifier.fillMaxWidth().padding(
            start = if (shelfChapter == null) ParkGap.iconEdge else 0.dp, end = ParkGap.iconEdge,
        ), verticalAlignment = Alignment.CenterVertically) {
            if (shelfChapter==null) {
                ParkBackButton(prefs, onClick=back)
                ParkBarTitle(prefs.tr("书库更新"))
                ParkTool(prefs.tr("筛选"), R.drawable.tune) { options=!options }
            } else {
                ShelfSegments(prefs, true, back, Modifier.weight(1f).padding(start=16.dp))
                PageTranslationAction(prefs,translation,true){translation=it}
                subscriptions?.let { IconButton(onClick=it){Icon(painterResource(R.drawable.settings_notice),prefs.tr("订阅"))} }
            }
            IconButton(onClick={if(working)job?.cancel() else check()}) {
                Icon(painterResource(if(working) R.drawable.close_action else R.drawable.refresh_action),prefs.tr(if(working)"停止" else "检查更新"))
            }
        }
        if(shelfChapter!=null) {
            Text(if(working) prefs.tr("正在检查书库更新") else if(lastCheck>0)
                prefs.tr("上次检查：{value0}",mapOf("value0" to prefs.relativeTimeLabel(lastCheck))) else prefs.tr("尚未检查过更新"),
                Modifier.padding(horizontal=16.dp,vertical=8.dp),style=MaterialTheme.typography.bodySmall,
                color=MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Row(Modifier.pageGutter().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                ParkFilterChip(category==null,{category=null},{Text(prefs.tr("全部"))},enabled=!working)
                for(row in data?.optJSONArray("categories").objects()){
                    val id=row.getLong("id")
                    ParkFilterChip(category==id,{category=id},{Text(row.getString("name"))},enabled=!working)
                }
            }
            if(options) {
                UpdateInterval(prefs,"书库更新",prefs.libraryHours,listOf(0,6,12,24,48,168)){hours->
                    scope.launch{try{prefs.updateInterval(false,hours)}catch(e:CancellationException){throw e}catch(_:Exception){error=true}}
                }
                val filters=mapOf("updateOnlyMultiChapter" to "只检查多章节作品","updateSkipUnread" to "跳过有未读章节的作品",
                    "updateSkipNotStarted" to "跳过还没开始读的作品","autoDownloadNew" to "自动下载新章节")
                for((key,label) in filters)Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
                    Text(prefs.tr(label),Modifier.weight(1f))
                    Switch(prefs.libraryOptions[key]==true,{value->scope.launch{
                        try{prefs.libraryOption(key,value)}catch(e:CancellationException){throw e}catch(_:Exception){error=true}
                    }},enabled=!working)
                }
            }
        }
        if(working) LinearProgressIndicator(Modifier.fillMaxWidth())
        else HorizontalDivider(Modifier.padding(horizontal=16.dp), color=MaterialTheme.colorScheme.outlineVariant)
        if(error)Failure("站点加载失败，请重试",prefs::tr,::check)
        result?.let {r->
            Text(prefs.updateOutcome(r),Modifier.padding(16.dp))
        }
        if (readFailed) Failure("加载失败",prefs::tr){ revision++ }
        if (editError) Text(prefs.tr("保存失败，请重试"),Modifier.padding(horizontal=16.dp),color=MaterialTheme.colorScheme.error)
        if (selected.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().pageGutter().horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                TextButton(onClick={selected=emptySet()},enabled=!editing){Text(prefs.tr("取消"))}
                Text(prefs.tr("已选 {value0}",mapOf("value0" to selected.size.toString())))
                val targets=entries.filter {key(it) in selected}
                TextButton(onClick={edit(targets,true)},enabled=!editing){Text(prefs.tr("标为已读"))}
                TextButton(onClick={edit(targets,false)},enabled=!editing){Text(prefs.tr("标为未读"))}
                TextButton(onClick={edit(targets,null)},enabled=!editing){Text(prefs.tr("下载"))}
            }
        }
        PullToRefreshBox(isRefreshing=working,onRefresh=::check,modifier=Modifier.fillMaxSize()) {
          LazyColumn(Modifier.fillMaxSize()) {
            if (shelfChapter!=null && data!=null && entries.isEmpty() && !error && !readFailed) {
                item { LibraryEmptyState(prefs,R.drawable.refresh_action,"暂无更新","下拉检查收藏中连载作品的新章节。自动检查可在“我的 → 书架与下载”中设置。") {
                    FilledTonalButton(onClick=::check,enabled=!working){ Text(prefs.tr("检查更新")) }
                } }
            }
            val groups=if(shelfChapter==null) mapOf("" to entries) else entries.groupBy {dateFormat.format(Date(it.getLong("fetched")))}
            for ((date,group) in groups){
                if(date.isNotEmpty())item { Text(date,Modifier.padding(horizontal=16.dp,vertical=8.dp),style=MaterialTheme.typography.labelLarge) }
                items(group,key={row->key(row).let {org.json.JSONArray(listOf(it.source,it.workId,it.chapterId)).toString()}}){ row ->
                    val id=key(row)
                    val translate=shelfChapter!=null && translation.enabled(prefs)
                    val stackActions = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 600 &&
                        androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
                    val actions: (@Composable () -> Unit)? = if (shelfChapter == null || selected.isNotEmpty()) null else {
                        {
                            Row {
                                TextButton(onClick = { open(id.source, id.workId) }) { Text(prefs.tr("打开详情")) }
                                TextButton(onClick = { edit(listOf(row), null) }, enabled = !editing) { Text(prefs.tr("下载")) }
                            }
                        }
                    }
                    ListItem(headlineContent={RemoteText(row.getString("title"),translate,prefs)},supportingContent={Column {
                        RemoteText(row.getString("label"),translate,prefs)
                        if(shelfChapter!=null && row.optBoolean("read"))Text(prefs.tr("已读"),style=MaterialTheme.typography.labelSmall)
                        else if (shelfChapter!=null && row.optInt("page")>0 && row.optInt("pages")>0)
                            Text(prefs.tr("读到 {value0}/{value1}",mapOf("value0" to (row.getInt("page")+1).toString(),"value1" to row.getInt("pages").toString())))
                        if (stackActions) actions?.invoke()
                    }},leadingContent=if(selected.isEmpty())null else {{Checkbox(id in selected,null)}},
                    trailingContent=if (stackActions) null else actions,
                    modifier=Modifier.combinedClickable(enabled=!editing,onLongClick=if(shelfChapter==null)null else {{toggle(row)}},onClick={
                        if(selected.isNotEmpty())toggle(row)
                        else if(shelfChapter==null)open(id.source,id.workId)
                        else shelfChapter(id.source,id.workId,id.chapterId)
                    }))
                }
            }
          }
        }
    }
}
