package com.hentaipark.hentai_park

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

@Composable
internal fun FavoriteMigration(store: ProgressStore, prefs: ReaderPreferences, works: List<LibraryWork>, onMigrated: () -> Unit = {}, leave: () -> Unit) {
    val context = LocalContext.current
    val reader = rememberSiteReader(prefs)
    val scope = rememberCoroutineScope()
    var index by rememberSaveable { mutableIntStateOf(0) }
    val work = works[index]
    val sites = remember { HomeShelves() }
    LoadHomeSites(sites,prefs,true)
    val catalog = sites.catalog.orEmpty()
    val kind = catalog.find { it.optString("key")==work.source }?.optString("type")?.takeIf(String::isNotBlank) ?: work.media
    val targets = catalog.filter { it.optString("key")!=work.source && it.isOrdinarySite() &&
        it.optBoolean("search") && it.optBoolean("detail") && it.optString("type")==kind }
    var busy by remember { mutableStateOf(false) }
    fun next() { if (index+1 == works.size) leave() else index++ }
    BackHandler { if(!busy) leave() }
    key(index) {
        var draft by rememberSaveable { mutableStateOf(work.title) }
        var term by rememberSaveable { mutableStateOf(draft.trim()) }
        var generation by remember { mutableIntStateOf(0) }
        var choice by remember { mutableStateOf<Pair<JSONObject,JSONObject>?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        LazyColumn(Modifier.fillMaxSize().systemBarsPadding().imePadding(),
            contentPadding=PaddingValues(start=16.dp,end=16.dp,bottom=16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            item {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    ParkBackButton(prefs, enabled=!busy, onClick=leave)
                    ParkBarTitle(if(works.size==1) prefs.tr("迁移到其他站点") else prefs.tr("迁移（{value0}/{value1}）",
                        mapOf("value0" to (index+1).toString(),"value1" to works.size.toString())))
                    if(works.size>1)ParkTool(prefs.tr("跳过"),enabled=!busy,onClick=::next)
                }
                Text(work.title,style=MaterialTheme.typography.titleMedium)
                Text(prefs.tr("当前来源：{value0}",mapOf("value0" to (catalog.find { it.optString("key")==work.source }?.optString("name") ?: work.source))),
                    style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                ParkSearchInput(draft,{if(!busy) draft=it},prefs.tr("搜索标题"),Modifier.fillMaxWidth().padding(vertical=8.dp)) {
                    if (!busy && draft.isNotBlank()) { term=draft.trim();generation++ }
                }
            }
            when {
                sites.failed -> item { Failure("站点加载失败，请重试",prefs::tr){sites.revision++} }
                sites.catalog==null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                targets.isEmpty() -> item { Text(prefs.tr("没有可迁移的目标站点"));Text(prefs.tr("需要至少一个其他已启用、支持搜索的同类站点")) }
            }
            items(targets,key={it.getString("key")}) { site ->
                val source=site.getString("key")
                var revision by remember { mutableIntStateOf(0) }
                val result by produceState<Result<List<JSONObject>>?>(null,source,term,generation,revision) {
                    value=null
                    value=try {
                        val options=JSONObject().put("keyword",term).put("page",1).put("filters",JSONObject()).put("common",JSONObject())
                        val response=reader.read(context,prefs.proxy){s,r -> s.browse(source,BrowseMethod.SEARCH,JSONArray().put(options).toString(),r)}
                        Result.success(JSONObject(response).getJSONArray("items").objects().filter{it.optString("id").isNotBlank()})
                    } catch(e:CancellationException){throw e} catch(e:Exception){Result.failure(e)}
                }
                Column {
                    Text(site.optString("name",source),style=MaterialTheme.typography.titleMedium)
                    val list=result?.getOrNull()
                    when {
                        result==null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        list==null -> SourceReadFailure(source,sourceMessage(result?.exceptionOrNull() as? Exception ?: IllegalStateException()),prefs){revision++}
                        list.isEmpty() -> Text(prefs.tr("没有找到"))
                        else -> LazyRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            items(list) { candidate ->
                                OutlinedCard(modifier=Modifier.width(160.dp).clickable(enabled=!busy){error=null;choice=site to candidate}) {
                                    Text(candidate.optString("title"),Modifier.padding(12.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        choice?.let { (site,candidate) ->
            val source=site.getString("key")
            var categories by remember { mutableStateOf(true) }
            var progress by remember { mutableStateOf(!prefs.incognito && kind!="game") }
            fun perform(remove:Boolean) {
                if(busy)return
                busy=true;error=null
                scope.launch {
                    try {
                        val id=candidate.getString("id")
                        val raw=reader.read(context,prefs.proxy){service,r ->
                            service.browse(source,BrowseMethod.DETAIL,JSONArray().put(id).put(candidate).toString(),r)}
                        val detail=JSONObject(raw)
                        require(detail.optString("id",id)==id && detail.optString("title").isNotBlank())
                        detail.put("id",id).put("mediaKind",kind).put("contentDomain",site.getString("category"))
                        val removed=withContext(Dispatchers.IO) {
                            store.migrateFavorite(work.source,work.workId,source,detail.toString(),categories,progress,remove)
                        }
                        val text=when {
                            removed -> prefs.tr("已迁移到 {value0}",mapOf("value0" to site.optString("name",source)))
                            remove -> prefs.tr("已复制到新的站点；未匹配的进度保留在原收藏中")
                            else -> prefs.tr("已复制到新的站点")
                        }
                        Toast.makeText(context,text,Toast.LENGTH_LONG).show()
                        onMigrated();choice=null;next()
                    } catch(e:CancellationException){throw e} catch(e:Exception){error=sourceMessage(e)}
                    finally { busy=false }
                }
            }
            AlertDialog(onDismissRequest={if(!busy)choice=null},title={Text(prefs.tr("迁移选项"))},text={
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(prefs.tr("目标：{value0} ·「{value1}」",mapOf("value0" to site.optString("name",source),"value1" to candidate.optString("title"))))
                    for (key in if(kind=="game") listOf("复制分类") else listOf("复制分类","复制已读章节")) {
                        val first=key=="复制分类"
                        val selected=if(first)categories else progress
                        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(selected,!busy && (first || !prefs.incognito),
                            Role.Checkbox){if(first)categories=it else progress=it},verticalAlignment=Alignment.CenterVertically) {
                            Checkbox(selected,null);Text(prefs.tr(key),Modifier.padding(start=8.dp))
                        }
                    }
                    if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(prefs.tr(it),color=MaterialTheme.colorScheme.error) }
                }
            },dismissButton={ TextButton(enabled=!busy,onClick={choice=null}){Text(prefs.tr("取消"))} },
                confirmButton={ Row {
                    TextButton(enabled=!busy,onClick={perform(false)}){Text(prefs.tr("复制"))}
                    Button(enabled=!busy,onClick={perform(true)}){Text(prefs.tr("迁移"))}
                } })
        }
    }
}
