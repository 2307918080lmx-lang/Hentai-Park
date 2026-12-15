package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal class RankingBoard(val manifest: JSONObject, val definition: JSONObject, val label: String, val metric: String) {
    val source = manifest.getString("key")
    val key = definition.getString("key")
    val id = "$source:$key"
    val category = definition.optString("category", manifest.optString("category"))
    val section = definition.optString("section", if (manifest.optBoolean("rankingOnly")) "market" else "site")
    val kind = definition.optString("kind", "work")
}

private fun JSONObject.group(name: String): JSONObject =
    optJSONObject(name) ?: JSONObject().also { put(name,it) }

private fun rememberBoard(state: JSONObject, board: RankingBoard) {
    state.put("category",board.category).put("section",board.section).put("kind",board.kind).put("selected",board.id)
    state.group("navigation").put("section-"+board.category,board.section)
        .put("kind-"+board.category+"-"+board.section,board.kind)
        .put("board-"+board.category+"-"+board.section+"-"+board.kind,board.id)
}

private fun chooseBoard(boards: List<RankingBoard>, saved: JSONObject, category: String,
                        section: String? = null, kind: String? = null): RankingBoard {
    val nav = saved.optJSONObject("navigation") ?: JSONObject()
    val rows = boards.filter { it.category == category }
    val sections = listOf("market","site").filter { s -> rows.any { it.section == s } }
    val active = (section ?: nav.optString("section-$category",saved.optString("section","market")))
        .takeIf { it in sections } ?: sections.first()
    val sectionRows = rows.filter { it.section == active }
    val kinds = kindNames.keys.filter { k -> sectionRows.any { it.kind == k } }
    val type = (kind ?: nav.optString("kind-$category-$active",saved.optString("kind","work")))
        .takeIf { it in kinds } ?: kinds.first()
    val selected = nav.optString("board-$category-$active-$type",saved.optString("selected"))
    val matching = sectionRows.filter { it.kind == type }
    return matching.find { it.id == selected } ?: matching.first()
}

private val kindNames = mapOf("work" to "作品榜","actress" to "女优榜","genre" to "分类榜","seller" to "卖家榜")
private val sectionNames = mapOf("market" to "市场排行榜","site" to "站点排行榜")

@Composable
private fun RankingChoice(value: String, choices: Map<String,String>, choose: (String)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        ParkMenuChip(choices[value].orEmpty(), false, { expanded = true })
        DropdownMenu(expanded, { expanded=false }) {
            choices.forEach { (id,label) ->
                DropdownMenuItem(text={Text(label)},onClick={expanded=false;choose(id)})
            }
        }
    }
}

private fun validOptions(definitions: List<JSONObject>, saved: JSONObject?): JSONObject {
    val values = JSONObject()
    for (definition in definitions) {
        val key = definition.getString("key")
        val choices = definition.optJSONArray("values").objects().map { it.get("value") }
        val prior = saved?.opt(key)
        val valid = if (definition.optString("type")=="multi")
            prior is JSONArray && (0 until prior.length()).all { choices.isEmpty() || prior.opt(it) in choices }
        else prior != null && prior != JSONObject.NULL && (choices.isEmpty() || prior in choices)
        values.put(key,if (valid) prior else definition.opt("default"))
    }
    return values
}

@Composable
internal fun Rankings(store: ProgressStore, prefs: ReaderPreferences, sites: List<JSONObject>,
                      displaySites: List<JSONObject>, initialDomain: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var boards by remember { mutableStateOf<List<RankingBoard>?>(null) }
    var loadFailure by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(sites,reload) {
        loadFailure=false
        val locale=prefs.copy.locale()
        try {
            boards=sourceCall(context,prefs.proxy) { service,request ->
                sites.filter { it.optBoolean("rankings") }.flatMap { site ->
                    val manifest=JSONObject(service.sourceManifest(site.getString("key"),request))
                    CopyCatalog(locale,manifest.optJSONObject("i18n")?.toString()).use { copy ->
                        manifest.optJSONArray("rankings").objects().map { def ->
                            RankingBoard(manifest,def,copy.text(def.optString("label",def.getString("key")),emptyMap()),
                                copy.text(def.optString("metric"),emptyMap()))
                        }.filter { it.kind in kindNames && it.section in sectionNames }
                    }
                }
            }
        } catch(e:CancellationException){throw e} catch(_:Exception){loadFailure=true}
    }
    if(loadFailure){Failure("站点加载失败，请重试",prefs::tr){reload++};return}
    val all=boards ?: run { CircularProgressIndicator();return }
    if(all.isEmpty()){Text(prefs.tr("暂无可用排行榜"),Modifier.padding(16.dp));return}
    val categories=remember(all,prefs.domainOrder){(discoveryDomains(prefs.domainOrder,"all","all")+all.map{it.category})
        .distinct().filter { category -> all.any { it.category==category } }}
    val saved=prefs.rankingSelection
    var domain by rememberSaveable { mutableStateOf(initialDomain.ifBlank { saved.optString("category","jav") }) }
    val active=chooseBoard(all,saved,domain.takeIf { it in categories } ?: categories.first())
    var saveFailed by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    fun edit(change:(JSONObject)->Unit,done:()->Unit={}) {
        if(pending)return
        pending=true;saveFailed=false
        scope.launch {
            try { prefs.editRanking(change);done() }
            catch(e:CancellationException){throw e} catch(_:StorageException){saveFailed=true}
            finally {pending=false}
        }
    }
    fun select(board:RankingBoard)=edit({ rememberBoard(it,board) }) { domain=board.category }
    var work by rememberSaveable { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<JSONObject?>(null) }
    var keyword by rememberSaveable { mutableStateOf<String?>(null) }
    var searchSite by rememberSaveable { mutableStateOf<String?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var detailRow by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(work!=null || keyword!=null || settings || detailRow!=null) {
        when {work!=null->{work=null;preview=null};keyword!=null->{keyword=null;searchSite=null};detailRow!=null->detailRow=null;else->settings=false}
    }
    val searches=displaySites.filter { it.optString("category")==active.category && it.optBoolean("search") && it.isOrdinarySite() }
    val searchPreference=saved.optJSONObject("searchSources")?.optString(active.category).orEmpty()
    val detailSites=sites.filter { site ->
        (site.optString("category")==active.category || all.any { it.source==site.optString("key") && it.category==active.category }) &&
            ((site.optBoolean("metadataDetail") && (site.optBoolean("metadataSearch") || site.optString("key")==active.source)) ||
                (!site.optBoolean("rankingOnly") && site.optBoolean("search") && site.optBoolean("detail")))
    }
    val detailPreference=saved.optJSONObject("detailSources")?.optString(active.category).orEmpty()
    var showBlocked by rememberSaveable { mutableStateOf(false) }
    detailRow?.let { encoded ->
        val row=remember(encoded){JSONObject(encoded)}
        RankingWorkInfo(store,prefs,active,row,detailSites,detailPreference)
        return
    }
    keyword?.let { query ->
        val site=searchSite
        if(site==null) AggregateSearch(store,prefs,searches,query)
        else SiteBrowser(store,prefs,site,work,preview,initialSearch=query) { preview=it;work=it.getString("id") }
        return
    }
    if(saveFailed)Text(prefs.tr("保存失败，请重试"),Modifier.padding(horizontal = ParkGap.page))
    if(settings){
        Text(prefs.tr("详情站点"),Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.m))
        val details=mapOf("" to prefs.tr("源站优先"))+detailSites.associate { it.getString("key") to it.getString("name") }
        RankingChoice(detailPreference.takeIf { it in details }.orEmpty(),details) { choice ->
            edit({ state ->
                val values=state.group("detailSources")
                if(choice.isBlank())values.remove(active.category) else values.put(active.category,choice)
            }) {settings=false}
        }
        Text(prefs.tr("搜索站点"),Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.m))
        val choices=mapOf("" to prefs.tr("全部"),"preferred" to prefs.tr("域首选项")) +
            searches.associate { it.getString("key") to it.getString("name") }
        RankingChoice(searchPreference.takeIf { it in choices }.orEmpty(),choices) { choice ->
            edit({ it.group("searchSources").put(active.category,choice) }) { settings=false }
        }
        return
    }
    key(active.id) {
        if(work==null) {
            Row(Modifier.pageGutter().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                RankingChoice(active.category,categories.associateWith { prefs.tr(domainNames[it] ?: it) }) {
                    select(chooseBoard(all,saved,it))
                }
                val rows=all.filter { it.category==active.category }
                RankingChoice(active.section,sectionNames.filterKeys { s -> rows.any { it.section==s } }.mapValues { prefs.tr(it.value) }) {
                    select(chooseBoard(all,saved,active.category,section=it))
                }
                val inSection=rows.filter { it.section==active.section }
                RankingChoice(active.kind,kindNames.filterKeys { k -> inSection.any { it.kind==k } }.mapValues { prefs.tr(it.value) }) {
                    select(chooseBoard(all,saved,active.category,active.section,it))
                }
                val available=inSection.filter { it.kind==active.kind }
                RankingChoice(active.id,available.associate { it.id to (it.manifest.getString("name")+" · "+it.label) }) { id ->
                    select(available.first{it.id==id})
                }
                SearchVisibilityOptions(prefs,showBlocked,false,{ showBlocked=it })
                ParkTool(prefs.tr("排行榜配置"), R.drawable.tune) { settings = true }
            }
            if(active.metric.isNotBlank())Text(active.metric, Modifier.padding(horizontal = ParkGap.page, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        RankingResults(store,prefs,active,work,preview,displaySites,showBlocked,onOptions={ values ->
            edit({ state -> rememberBoard(state,active);state.group("options").put(active.id,values) })
        },openSearch={ query ->
            searchSite=if(searchPreference=="preferred") searches.firstOrNull()?.getString("key")
                else searches.find { it.getString("key")==searchPreference }?.getString("key")
            keyword=query
        },openInfo={item ->
            val row=JSONObject()
            for(field in listOf("id","workId","keyword","title","url")) if(!item.isNull(field))row.put(field,item.get(field))
            detailRow=row.toString()
        }) { preview=it;work=it.getString("id") }
    }
}

@Composable
private fun RankingResults(store:ProgressStore,prefs:ReaderPreferences,board:RankingBoard,id:String?,preview:JSONObject?,
                           sites:List<JSONObject>,showBlocked:Boolean,onOptions:(JSONObject)->Unit,openSearch:(String)->Unit,openInfo:(JSONObject)->Unit,open:(JSONObject)->Unit) {
    val context=LocalContext.current
    val reader=rememberSiteReader(prefs)
    var definitions by remember { mutableStateOf<List<JSONObject>?>(null) }
    var failure by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(board,attempt){
        failure=false
        val declared=board.definition.optJSONArray("options").objects()
        try {
            definitions=if(declared.none { it.optBoolean("dynamic") }) declared else
                JSONArray(reader.read(context,prefs.proxy){s,r->s.browse(board.source,BrowseMethod.RANKING_OPTIONS,JSONArray().put(board.key).toString(),r)}).objects()
        } catch(e:CancellationException){throw e} catch(_:Exception){failure=true}
    }
    if(failure){Failure("站点加载失败，请重试",prefs::tr){attempt++};return}
    val options=definitions ?: run { CircularProgressIndicator();return }
    val saved = prefs.rankingSelection
    val selected = validOptions(options, saved.optJSONObject("options")?.optJSONObject(board.id))
    var saveAttempt by remember { mutableIntStateOf(0) }
    var saveFailed by remember { mutableStateOf(false) }
    LaunchedEffect(board, options, saved, saveAttempt) {
        saveFailed = false
        try {
            prefs.editRanking { current ->
                if (prefs.rankingSelection === saved) {
                    rememberBoard(current, board)
                    current.group("options").put(board.id, selected)
                }
            }
        } catch (_: StorageException) {
            saveFailed = true
        }
    }
    if (saveFailed) Failure("保存失败，请重试", prefs::tr) { saveAttempt++ }
    val filters=JSONObject().put("options",selected).toString()
    var filtering by rememberSaveable { mutableStateOf(false) }
    if(options.isNotEmpty() && id==null)TextButton(onClick={filtering=true}){Text(prefs.tr("筛选"))}
    if(filtering){
        val copy=remember(board){CopyCatalog(prefs.copy.locale(),board.manifest.optJSONObject("i18n")?.toString())}
        DisposableEffect(copy){onDispose{copy.close()}}
        val resolved=remember(options){options.map{JSONObject(it.toString()).apply{remove("dynamic")}}}
        DiscoveryFilters(board.source,board.key,"",resolved,JSONObject(),filters,copy,prefs,{filtering=false}) {
            onOptions(validOptions(options,JSONObject(it).optJSONObject("options")));filtering=false
        }
    }
    SiteBrowser(store,prefs,board.source,id,preview,catalog=sites,chart=board,chartOptions=filters,chartShowBlocked=showBlocked,openChartSearch=openSearch,chartDetails=openInfo,select=open)
}

@Composable
internal fun RankingResultRow(row:JSONObject,site:JSONObject,prefs:ReaderPreferences,images:uniffi.park_ffi.SourceImages?,allowed:Boolean,search:Boolean,open:()->Unit,detail:(()->Unit)?) {
    val context=LocalContext.current
    val title=row.optString("title")
    var expanded by rememberSaveable {mutableStateOf(false)}
    var browser by rememberSaveable {mutableStateOf(false)}
    val raw=row.optString("url")
    val url=remember(raw){runCatching {java.net.URI(raw)}.getOrNull()?.takeIf{it.scheme=="https" && it.host!=null && it.rawUserInfo==null}}
    if(browser && url!=null) SiteDocumentPage(site.getString("key"),site,raw,false,prefs,{browser=false})
    Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=8.dp)) {
        Row {
            row.optString("cover").takeIf{it.startsWith("https://")}?.let { address->
                OnlinePicture(images,address,title,prefs,cover=true,sourceBlurred=row.optBoolean("coverBlurred"),
                    modifier=Modifier.size(60.dp,80.dp).clickable(enabled=allowed,onClick=open))
            }
            Column(Modifier.weight(1f).clickable{expanded=!expanded}) {
                Text(title,maxLines=if(expanded) Int.MAX_VALUE else 2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                for(field in listOf("rank","subtitle","description","workCount")) {
                    val value=row.optString(field)
                    if(value.isNotBlank()) Text(when(field) {
                        "rank"->prefs.tr("第 {rank} 名",mapOf("rank" to value))
                        "workCount"->prefs.tr("作品数：{count}",mapOf("count" to value))
                        else->value
                    },maxLines=if(expanded) Int.MAX_VALUE else 2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
            if(url!=null) TextButton(onClick={
                if(allowedSiteDocument(url,site)) browser=true
                else try {context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(raw)))}
                catch(_:android.content.ActivityNotFoundException){android.widget.Toast.makeText(context,prefs.tr("无法打开原站"),android.widget.Toast.LENGTH_SHORT).show()}
            }){Text(prefs.tr("打开原站"))}
        }
        Row {
            if(detail!=null) TextButton(onClick=detail){Text(prefs.tr("详情"))}
            if(allowed && (search || detail==null)) TextButton(onClick=open){Text(prefs.tr(if(search)"搜索" else "详情"))}
        }
    }
}
