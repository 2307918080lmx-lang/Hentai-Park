package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.CopyCatalog
import uniffi.park_ffi.SourceImages

internal class CommentPage(val parent: String?, initial: List<JSONObject>) {
    val list = LazyListState()
    var rows by mutableStateOf(initial)
    var sorts by mutableStateOf(emptyList<JSONObject>())
    var order by mutableStateOf("default")
    var total by mutableStateOf<Int?>(null)
    var page = 0
    var cursor: String? = null
    val seen = mutableSetOf<String>()
    var more by mutableStateOf(true)
    var loading by mutableStateOf(true)
    var pulling by mutableStateOf(false)
    var failure by mutableStateOf<String?>(null)
    var revision by mutableIntStateOf(0)
    var translationOverride by mutableStateOf(PageTranslation.Default)
    fun request() { loading=true; failure=null; revision++ }
    fun refresh(sort: String, fromPull: Boolean = false) {
        pulling=fromPull
        order=sort; rows=emptyList(); total=null; page=0; cursor=null; seen.clear(); more=true; request()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetailComments(source: String, id: String, detail: JSONObject, site: JSONObject, reader: ManualSiteReader,
                            stack: androidx.compose.runtime.snapshots.SnapshotStateList<CommentPage>,
                            state: androidx.compose.runtime.saveable.SaveableStateHolder,
                            prefs: ReaderPreferences, images: SourceImages?, onLink: (String)->Unit) {
    val context=LocalContext.current
    val page=stack.last()
    val translating=page.translationOverride.enabled(prefs)
    val copy=remember(site,prefs.copy.locale()){ CopyCatalog(prefs.copy.locale(),site.optJSONObject("i18n")?.toString()) }
    DisposableEffect(copy){ onDispose{copy.close()} }
    BackHandler(stack.size>1) {
        state.removeState("reply:" + stack.removeAt(stack.lastIndex).parent)
    }
    LaunchedEffect(page,page.revision) {
        if (!page.loading) return@LaunchedEffect
        try {
            val options=JSONObject().put("page",page.page+1).put("cursor",page.cursor ?: JSONObject.NULL)
                .put("sort",page.order).put("parentId",page.parent ?: JSONObject.NULL)
                .put("context",JSONObject().put("url",detail.optString("url")))
            val result=JSONObject(reader.read(context,prefs.proxy){ service,request ->
                service.browse(source,BrowseMethod.COMMENTS,JSONArray().put(id).put(options).toString(),request)
            })
            val reset=result.optBoolean("reset")
            if(reset) page.seen.clear()
            val original=if(reset) emptyList() else page.rows
            page.rows=(original + result.getJSONArray("items").objects()).distinctBy { it.getString("id") }
            page.sorts=result.optJSONArray("sorts").objects().ifEmpty { page.sorts }
            page.page=result.optInt("page",if(reset)1 else page.page+1)
            page.total=(result.opt("total") as? Number)?.toInt() ?: page.total
            page.cursor=result.opt("cursor") as? String
            val repeated=page.cursor?.let { !page.seen.add(it) } ?: false
            page.more=result.optBoolean("hasNext") && !repeated
            if(repeated && result.optBoolean("hasNext")) page.failure="分页链接无效"
        } catch(e: CancellationException){throw e}
        catch(e: Exception){page.failure=sourceMessage(e)}
        page.loading=false
        page.pulling=false
    }
    val byId=remember(page.rows){page.rows.associateBy { it.getString("id") }}
    val children=remember(page.rows){page.rows.groupBy { it.optString("parentId") }}
    val roots=remember(page.rows) { page.rows.filter { row ->
        val seen=mutableSetOf(row.getString("id"))
        var ancestor=byId[row.optString("parentId")]
        if(ancestor==null) true else {
            while(ancestor!=null && seen.add(ancestor.getString("id")) && seen.size<=6) ancestor=byId[ancestor.optString("parentId")]
            ancestor!=null
        }
    } }
    TranslationPage(page) {
        state.SaveableStateProvider(page.parent?.let { "reply:$it" } ?: "root") {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    val heading = page.total?.let {
                        prefs.tr(if (page.parent == null) "评论 · {count}" else "回复 · {count}", mapOf("count" to it.toString()))
                    } ?: prefs.tr(if (page.parent == null) "评论" else "回复")
                    ParkBarTitle(heading)
                    PageTranslationAction(prefs,page.translationOverride,true) { page.translationOverride=it }
                    IconButton(onClick = { page.refresh(page.order) }) {
                        Icon(painterResource(R.drawable.refresh_action), prefs.tr("刷新"))
                    }
                }
                PullToRefreshBox(isRefreshing=page.pulling,
                    onRefresh={page.refresh(page.order, fromPull=true)}, modifier=Modifier.fillMaxSize()) {
                    LazyColumn(state=page.list,modifier=Modifier.fillMaxSize(),
                        contentPadding=PaddingValues(start = ParkGap.page, end = ParkGap.page, bottom = ParkGap.page),
                        verticalArrangement=Arrangement.spacedBy(ParkGap.m)) {
                        if(page.parent==null && page.sorts.isNotEmpty()) item {
                            Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
                                horizontalArrangement=Arrangement.spacedBy(ParkGap.m)) {
                                for ((index,sort) in page.sorts.withIndex()) {
                                    val value=sort.getString("value")
                                    ParkTab(copy.text(sort.optString("label",value),emptyMap()),
                                        selected=page.order==value || page.order=="default" && index==0) { page.refresh(value) }
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        items(roots,key={it.getString("id")}) { comment ->
                            CommentRow(comment,children,emptySet(),images,prefs,translating,onLink) { row,replies ->
                                stack.add(CommentPage(row.getString("id"),replies))
                            }
                        }
                        item { when {
                            page.loading -> { if(!page.pulling) CircularProgressIndicator() }
                            page.failure!=null -> SourceReadFailure(source,page.failure!!,prefs){ if(page.more)page.request() else page.refresh(page.order) }
                            page.more -> TextButton(onClick={page.request()}){Text(prefs.tr("加载更多"))}
                            page.rows.isEmpty() -> Text(prefs.tr("暂无评论"))
                        } }
                    }
                }
            }
        }
    }
}

@Composable
private fun CommentRow(row: JSONObject, children: Map<String,List<JSONObject>>, ancestors: Set<String>, images: SourceImages?,
                       prefs: ReaderPreferences, translating: Boolean, onLink: (String)->Unit,
                       openReplies: (JSONObject,List<JSONObject>)->Unit) {
    val id=row.getString("id")
    val visited=ancestors+id
    val replies=(row.optJSONArray("replies").objects()+children[id].orEmpty()).distinctBy { it.getString("id") }.filter { it.getString("id") !in visited }
    var showAll by rememberSaveable(id){mutableStateOf(false)}
    var revealed by rememberSaveable(id){mutableStateOf(false)}
    var expanded by rememberSaveable(id){mutableStateOf(false)}
    val parts = row.optJSONArray("body").objects()
    val long = parts.sumOf { it.optString("text").length } > 800
    Column {
        val author=row.optJSONObject("author")
        val name=author?.optString("name").orEmpty()
        FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            author?.optString("avatar")?.takeIf { it.isNotEmpty() }?.let { avatar ->
                OnlinePicture(images,avatar,name,prefs,modifier=Modifier.size(28.dp))
            }
            Text(name.ifBlank { prefs.tr("匿名") },style=MaterialTheme.typography.labelLarge)
            for (badge in author?.optJSONArray("badges").strings()) Text(badge,style=MaterialTheme.typography.labelSmall)
        }
        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            row.optString("date").takeIf { it.isNotBlank() }?.let { Text(it,style=MaterialTheme.typography.bodySmall) }
            (row.opt("likes") as? Number)?.let { Text("♡ $it",style=MaterialTheme.typography.bodySmall) }
            (row.opt("rating") as? Number)?.let { Text("☆ $it/5",style=MaterialTheme.typography.bodySmall) }
        }
        if(ancestors.isEmpty()) (row.opt("parentId") as? String)?.takeIf { it.isNotEmpty() }?.let {
            Text(prefs.tr("回复 #{id}",mapOf("id" to it)),style=MaterialTheme.typography.labelSmall)
        }
        if(row.optBoolean("spoiler") && !revealed) {
            TextButton(onClick={revealed=true}) { Text(prefs.tr("显示剧透评论")) }
        } else {
            var left = if (long && !expanded) 800 else Int.MAX_VALUE
            for(part in parts){
                if (left <= 0) break
                val fullText = part.optString("text")
                val text = if (fullText.length > left) fullText.take(left) + "…" else fullText
                if (part.optString("type") != "image") left -= fullText.length
                when(part.optString("type")){
                    "text","quote" -> RemoteText(text,translating,prefs)
                    "image" -> {
                        val address = part.getString("url")
                        OnlinePicture(images,address,text,prefs,modifier=Modifier.sizeIn(maxWidth=360.dp,maxHeight=240.dp),
                            failureContent={ TextButton(onClick={onLink(address)}) { Text(prefs.tr("查看图片")) } })
                    }
                    "link" -> TextButton(onClick={onLink(part.optString("url"))}){Text(text.ifBlank { part.optString("url") })}
                }
            }
            if (long) TextButton(onClick={expanded=!expanded}) { Text(prefs.tr(if(expanded)"收起" else "展开全文")) }
        }
        if(visited.size<=5) Column(Modifier.padding(start=12.dp)) {
                for(child in if(showAll)replies else replies.take(2)) key(child.getString("id")){
                    CommentRow(child,children,visited,images,prefs,translating,onLink,openReplies)
                }
                if(replies.size>2) TextButton(onClick={showAll=!showAll}){Text(prefs.tr(if(showAll)"收起回复" else "展开回复"))}
            }
            val count=row.optInt("replyCount")
            if(row.optBoolean("repliesAvailable")) TextButton(onClick={openReplies(row,replies)}) {
                Text(if(count>0)prefs.tr("查看回复 · {count}",mapOf("count" to count.toString())) else prefs.tr("查看回复"))
            } else if(count>replies.size) Text(prefs.tr("回复 · {count}",mapOf("count" to count.toString())))
    }
}
