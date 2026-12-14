package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

/** 只在打开菜单时构建作品快照，保留站点原文供收藏、相似作品匹配与屏蔽使用。 */
@Composable
internal fun BrowseWorkActions(
    store: ProgressStore, prefs: ReaderPreferences, site: JSONObject, catalog: List<JSONObject>,
    row: JSONObject, progress: WorkCardProgress, dismiss: () -> Unit, changed: () -> Unit,
    openExisting: (String, String) -> Unit, open: (JSONObject) -> Unit,
) {
    val source = site.getString("key")
    val id = row.getString("id")
    val title = row.optString("title").ifBlank { row.optString("name").ifBlank { id } }
    val preview = remember(site, row) {
        JSONObject(row.toString()).apply {
            if (optString("mediaKind").isBlank()) put("mediaKind", site.optString("type"))
            if (optString("contentDomain").isBlank()) put("contentDomain", site.optString("category"))
        }
    }
    WorkActions(store, prefs, source, id, title, remember(catalog) { catalog.associateBy { it.getString("key") } },
        changed = { dismiss(); changed() }, dismiss = dismiss,
        details = { dismiss(); open(row) },
        openExisting = { key, work -> dismiss(); openExisting(key, work) },
        preview = preview, position = progress.position(source, id),
        canInteract = site.optJSONObject("capabilities")?.optBoolean("interaction") ?: site.optBoolean("interaction"))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkActions(store: ProgressStore, prefs: ReaderPreferences, source: String, id: String,
    title: String, sites: Map<String,JSONObject>, changed: () -> Unit, dismiss: () -> Unit,
    details: () -> Unit, openExisting: (String,String) -> Unit, position: HistoryPosition? = null,
    preview: JSONObject? = null, initialFavorite: Boolean? = null, canInteract: Boolean = sites[source]?.optBoolean("interaction")==true) {
    val context=LocalContext.current
    val undo = LocalWorkUndo.current
    val reader=rememberSiteReader(prefs)
    val scope=rememberCoroutineScope()
    var page by remember(source,id) { mutableStateOf("menu") }
    var item by remember(source,id) { mutableStateOf<JSONObject?>(null) }
    var favorite by remember(source,id) { mutableStateOf(initialFavorite ?: false) }
    var authors by remember { mutableStateOf(emptyList<String>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(source,id,reload) {
        try {
            val saved=withContext(Dispatchers.IO) {
                (initialFavorite ?: store.isFavorite(source,id)) to store.storedWork(source,id)
            }
            favorite=saved.first
            val summary=saved.second?.let(::JSONObject) ?: JSONObject()
            preview?.let { item -> for (key in item.keys()) if (!summary.has(key)) summary.put(key,item.get(key)) }
            item=summary.put("id",id).put("title",title)
            error=null
        } catch(e:CancellationException){throw e} catch(_:Exception){error="加载失败"}
    }
    fun perform(failure:String="保存失败，请重试", action:suspend ()->Unit) {
        if(busy)return
        busy=true
        scope.launch {
            try {error=null;action()}
            catch(e:CancellationException){throw e}
            catch(_:Exception){error=failure}
            finally {busy=false}
        }
    }
    fun notifyUser(message:String) {
        android.widget.Toast.makeText(context,prefs.tr(message),android.widget.Toast.LENGTH_SHORT).show()
    }
    val summary=item
    if(page=="interaction") { SiteInteractionDialog(source,id,prefs,dismiss);return }
    if(page=="categories" && summary!=null) {
        FavoriteCategories(store,prefs,source,id,dismiss) { ids->
            withContext(Dispatchers.IO){store.favoriteWithCategories(source,summary.toString(),ids)}
            changed()
        }
        return
    }
    ModalBottomSheet(onDismissRequest={if(!busy)dismiss()},
        sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            ListItem(headlineContent={RemoteText(title,prefs.autoTranslate && source !in setOf("local","tavern-session"),
                prefs,MaterialTheme.typography.titleMedium,maxLines=2)},
                supportingContent={Text(summary?.optString("subtitle")?.ifBlank { id } ?: id)})
            HorizontalDivider()
            if(page=="authors") {
                Text(prefs.tr("屏蔽作者"),Modifier.padding(16.dp),style=MaterialTheme.typography.titleMedium)
                for(author in authors) WorkMenuRow(author,!busy) {
                    perform {undo.block(source,id,"blockedAuthors",author);changed()}
                }
            } else if(summary!=null) {
                if(canInteract)
                    WorkMenuRow(prefs.tr("原站互动"),!busy) { page="interaction" }
                WorkMenuRow(prefs.tr("屏蔽作品"),!busy) {
                    perform {undo.block(source,id,"blockedWorks",title);changed()}
                }
                WorkMenuRow(prefs.tr("屏蔽作者"),!busy) {
                    perform("作者信息获取失败，请重试") {
                        authors=summary.filterAuthors()
                        val post=summary.optString("presentation")!="work" && summary.optJSONArray("media")!=null
                        if(authors.isEmpty() && !post) {
                            val args=JSONArray().put(id).put(summary).toString()
                            val raw=reader.read(context,prefs.proxy){ service,request->
                                service.browse(source,BrowseMethod.DETAIL,args,request)
                            }
                            val result=JSONObject(raw)
                            require(result.optString("id",id)==id)
                            authors=result.filterAuthors()
                        }
                        if(authors.isEmpty()) {notifyUser("本站未提供作者信息");dismiss()} else page="authors"
                    }
                }
                WorkFavoriteAction(store,prefs,source,id,summary,favorite,sites.values.toList(),{changed()},
                    {target->openExisting(target.getString("source"),target.getString("id"))},dismiss) { enabled,toggle->
                    WorkMenuRow(prefs.tr(if(favorite)"取消应用内收藏" else "应用内收藏"),enabled && !busy,toggle)
                }
                if(favorite) WorkMenuRow(prefs.tr("设置分类"),!busy) { page="categories" }
                WorkMenuRow(prefs.tr("打开详情"),!busy,details)
                if(position!=null) WorkMenuRow(prefs.tr("删除阅读记录"),!busy) {
                    perform {withContext(Dispatchers.IO){store.removeHistoryPositions(listOf(position))};changed()}
                }
            } else if(error==null) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { if(summary==null) Failure(it,prefs::tr){reload++}
                else Text(prefs.tr(it),Modifier.padding(16.dp),color=MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun WorkMenuRow(label:String, enabled:Boolean, action:()->Unit) {
    ListItem(headlineContent={Text(label)},modifier=Modifier.fillMaxWidth().clickable(enabled=enabled,onClick=action))
}
