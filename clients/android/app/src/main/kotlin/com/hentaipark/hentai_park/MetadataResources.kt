package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import kotlinx.coroutines.awaitCancellation
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SourceImages
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import java.net.URI
import java.net.URLDecoder

private fun copyMetadata(context:Context,prefs:ReaderPreferences,value:String) {
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("",value))
    Toast.makeText(context,prefs.tr("已复制"),Toast.LENGTH_SHORT).show()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MetadataActions(sourceKey:String,detail:JSONObject,site:JSONObject,catalog:List<JSONObject>,prefs:ReaderPreferences,navigate:(JSONObject)->Unit) {
    val context=LocalContext.current
    val category=site.optString("category")
    val address=detail.optString("url")
    var original by rememberSaveable(address){mutableStateOf(false)}
    if(original) SiteDocumentPage(sourceKey,site,address,false,prefs,{original=false})
    val code=detail.optString("code")
    val jav=category=="jav"
    val keyword=if(jav) code else detail.optString("title")
    if(code.isNotBlank()) Text(code,style=MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        TextButton(onClick={original=true}) { Text(prefs.tr("原站")) }
        if(code.isNotBlank()) OutlinedButton(onClick={copyMetadata(context,prefs,code)}) { Text(prefs.tr(if(jav) "复制番号" else "复制编号")) }
        if(keyword.isNotBlank()) OutlinedButton(onClick={
            val preferred=prefs.rankingSelection.optJSONObject("searchSources")?.optString(category)
            val choices=catalog.filter { it.optString("category")==category && it.optBoolean("search") && it.isOrdinarySite() }
            val source=if(preferred=="preferred") choices.firstOrNull() else choices.find { it.optString("key")==preferred }
            val route=JSONObject().put("keyword",keyword)
            if(source==null) route.put("type","domain") else route.put("type","search").put("source",source.getString("key"))
            navigate(route)
        }) { Text(prefs.tr(if(jav) "搜索 JAV 站点" else "搜索")) }
    }
}

private data class MetadataMagnet(val hash:String,val url:String,val name:String,val info:String,val tags:List<String>)

private fun magnetText(data:JSONObject,key:String,required:Boolean=false,limit:Int=4096):String {
    if(data.isNull(key) && !required) return ""
    val value=data.get(key) as String
    require(value.length<=limit && (!required || value.isNotBlank()) && value.none { it.code in 0..8 || it.code in 11..12 || it.code in 14..31 || it.code==127 })
    return value.trim()
}

private fun magnetHash(address:String):String {
    val uri=URI(address)
    require(uri.scheme.equals("magnet",true) && uri.rawFragment==null && uri.rawSchemeSpecificPart.startsWith("?"))
    fun decode(value:String)=URLDecoder.decode(value,"UTF-8")
    val topic=uri.rawSchemeSpecificPart.drop(1).split('&').filter { decode(it.substringBefore('='))=="xt" }
        .single().let {decode(it.substringAfter('=',""))}
    require(topic.startsWith("urn:btih:",true))
    val hash=topic.substring(9).uppercase(java.util.Locale.ROOT)
    if(hash.matches(Regex("[A-F0-9]{40}"))) return hash
    require(hash.matches(Regex("[A-Z2-7]{32}")))
    var buffer=0
    var bits=0
    val hex="0123456789ABCDEF"
    return buildString {
        for(c in hash) {
            buffer=(buffer shl 5) or "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(c)
            bits+=5
            if(bits>=8) {
                bits-=8
                val byte=(buffer ushr bits) and 255
                append(hex[byte ushr 4]);append(hex[byte and 15])
            }
        }
    }
}

internal fun validMagnetCount(raw: String) = readMagnets(raw).size

private fun readMagnets(raw:String):List<MetadataMagnet> {
    val list=JSONArray(raw)
    require(list.length()<=500)
    return List(list.length()) { index ->
        val row=list.getJSONObject(index)
        val url=magnetText(row,"url",true,16384)
        val tags=if(row.isNull("tags")) JSONArray() else row.getJSONArray("tags")
        require(tags.length()<=100)
        MetadataMagnet(magnetHash(url),url,magnetText(row,"name",true),
            listOf(magnetText(row,"size"),magnetText(row,"date")).filter(String::isNotEmpty).joinToString(" · "),
            List(tags.length()) { magnetText(JSONObject().put("tag",tags.get(it)),"tag",true) })
    }.distinctBy { it.hash }
}

@Composable
internal fun MetadataMagnets(source:String,id:String,prefs:ReaderPreferences,reader:ManualSiteReader) {
    val context=LocalContext.current
    var attempt by remember(source,id) {mutableIntStateOf(0)}
    var rows by remember(source,id) {mutableStateOf<List<MetadataMagnet>?>(null)}
    var error by remember(source,id) {mutableStateOf<String?>(null)}
    LaunchedEffect(source,id,prefs.proxy,attempt) {
        rows=null;error=null
        try {
            rows=readMagnets(reader.read(context,prefs.proxy){s,r->s.browse(source,BrowseMethod.METADATA_MAGNETS,JSONArray().put(id).toString(),r)})
        } catch(e:CancellationException){throw e}
        catch(e:Exception){error=sourceMessage(e)}
    }
    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(prefs.tr("磁链资源"),style=MaterialTheme.typography.titleMedium)
        val list=rows
        when {
            error!=null -> SourceReadFailure(source,error!!,prefs){attempt++}
            list==null -> CircularProgressIndicator()
            list.isEmpty() -> Text(prefs.tr("暂无磁链资源"))
            else -> for(row in list) {
                Text(row.name,style=MaterialTheme.typography.titleSmall)
                if(row.info.isNotEmpty()) Text(row.info)
                if(row.tags.isNotEmpty()) Text(row.tags.joinToString(" · "))
                Row {
                    TextButton(onClick={copyMetadata(context,prefs,row.url)}) {Text(prefs.tr("复制磁链"))}
                    TextButton(onClick={
                        try {context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(row.url)))}
                        catch(_:android.content.ActivityNotFoundException){Toast.makeText(context,prefs.tr("无法打开磁链，请安装支持磁链的应用或复制链接"),Toast.LENGTH_SHORT).show()}
                    }) {Text(prefs.tr("打开磁链"))}
                }
            }
        }
    }
}

private val metadataHost = Regex("""(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,}""")

private fun metadataUrl(data:JSONObject,key:String,required:Boolean=false):String {
    val raw=magnetText(data,key,required)
    if(raw.isEmpty()) return raw
    val uri=URI(raw)
    val host=uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
    require(uri.scheme=="https" && uri.rawUserInfo==null && uri.port==-1 && metadataHost.matches(host) &&
            !host.endsWith(".local") && !host.endsWith(".localhost"))
    return raw
}

internal fun validateMetadata(row:JSONObject,site:JSONObject,details:Boolean=true) {
    for(field in listOf("id","code","title")) magnetText(row,field,true,if(field=="title") 4096 else 256)
    require(allowedSiteDocument(URI(metadataUrl(row,"url",true)),site))
    metadataUrl(row,"cover")
    if(!details) return
    magnetText(row,"description",limit=65536)
    for(field in listOf("releaseDate","duration","director","studio","publisher","series","rating")) magnetText(row,field)
    for(field in listOf("actors","authors","tags","images")) {
        if(row.isNull(field)) continue
        val rows=row.getJSONArray(field)
        require(rows.length()<=100)
        val unique=LinkedHashMap<String,JSONObject>()
        for(i in 0 until rows.length()) {
            val value=rows.get(i)
            if(field=="images"){
                val image=value as? JSONObject ?: JSONObject().put("url",value)
                val url=metadataUrl(image,"url",true)
                metadataUrl(image,"thumbnail")
                unique.putIfAbsent(url,image)
            } else magnetText(JSONObject().put("value",value),"value",true)
        }
        if(field=="images") row.put(field,JSONArray(unique.values))
    }
}

internal fun allowedSiteDocument(address:URI,site:JSONObject):Boolean {
    val host=address.host?.lowercase(java.util.Locale.ROOT) ?: return false
    if(host=="localhost" || host.endsWith(".local") || host.endsWith(".localhost") || host.contains(':') || host.all { it.isDigit() || it=='.' }) return false
    val domains=site.optJSONArray("domains").strings()+listOfNotNull(runCatching {URI(site.optString("homepage")).host}.getOrNull())
    return address.scheme.equals("https",true) && address.rawUserInfo==null && address.port in listOf(-1,443) && domains.any {
        if(it.startsWith("*.")) host.endsWith(it.drop(1),true) && '.' !in host.dropLast(it.length-1)
        else host.equals(it,true) || host.endsWith("."+it,true)
    }
}

@Composable
internal fun MetadataPage(store:ProgressStore,prefs:ReaderPreferences,initialSource:String,initialId:String?,seed:JSONObject?,
                         manifest:JSONObject,catalog:List<JSONObject>,initialKeyword:String,origin:JSONObject?,initialImages:SourceImages?) {
    val context=LocalContext.current
    val reader=rememberSiteReader(prefs)
    val category=origin?.optString("category")?.takeIf(String::isNotBlank) ?: manifest.optString("category")
    var sites by remember(catalog){mutableStateOf(catalog)}
    var source by rememberSaveable(initialSource,initialId){mutableStateOf(initialSource)}
    var query by rememberSaveable(initialSource,initialId){mutableStateOf(initialKeyword.ifBlank {seed?.optString("code").orEmpty()})}
    var term by rememberSaveable {mutableStateOf(query)}
    var id by rememberSaveable(initialSource,initialId){mutableStateOf(initialId)}
    var menu by remember {mutableStateOf(false)}
    var attempt by remember {mutableIntStateOf(0)}
    var results by remember(source,term){mutableStateOf<List<JSONObject>?>(null)}
    var error by remember(source,term){mutableStateOf<String?>(null)}
    var site by remember(source){mutableStateOf(manifest.takeIf {source==initialSource})}
    var images by remember(source){mutableStateOf<SourceImages?>(null)}
    var setupError by remember(source){mutableStateOf<String?>(null)}
    var baseAttempt by remember {mutableIntStateOf(0)}
    LaunchedEffect(source,baseAttempt,prefs.proxy){
        var acquired:SourceImages?=null
        setupError=null
        try {
            if(sites.isEmpty()) sites=JSONArray(sourceCall(context,prefs.proxy){s,r->s.discoverySources(r)}).objects()
            if(source!=initialSource){
                site=JSONObject(sourceCall(context,prefs.proxy){s,r->s.sourceManifest(source,r)})
                sourceCall(context,prefs.proxy){s,r->acquired=s.sourceImages(source,store,r)}
                images=acquired
            }
            awaitCancellation()
        } catch(e:CancellationException){throw e}
        catch(e:Exception){setupError=sourceMessage(e)}
        finally{images=null;acquired?.close()}
    }
    val current=site
    LaunchedEffect(source,term,attempt,current,prefs.proxy){
        if(current==null || term.isBlank() || id!=null) return@LaunchedEffect
        error=null;results=null
        try {
            val args=JSONArray().put(term).put(JSONObject().put("category",category))
            val raw=reader.read(context,prefs.proxy){s,r->s.browse(source,BrowseMethod.METADATA_SEARCH,args.toString(),r)}
            val rows=JSONArray(raw)
            require(rows.length()<=100)
            val records=List(rows.length()) {rows.getJSONObject(it).also {row->validateMetadata(row,current,false)}}
            results=records
            fun normalized(value:String)=value.uppercase(java.util.Locale.ROOT).filterNot { it.isWhitespace() || it in "_-:：/\\.,，。!?！？()（）[]【】" }
            records.singleOrNull {normalized(it.getString("code"))==normalized(term)}?.let{id=it.getString("id")}
        } catch(e:CancellationException){throw e}
        catch(e:Exception){error=sourceMessage(e)}
    }
    fun submit(word:String) { query=word;term=word.trim();id=null;results=null;error=null;attempt++ }
    val selected=id
    BackHandler(selected!=null && results!=null){id=null}
    Column(Modifier.fillMaxSize()){
        ParkSearchInput(query, { if (it.isEmpty()) submit("") else query = it },
            prefs.tr("搜索作品资料"), Modifier.padding(horizontal = ParkGap.page, vertical = 4.dp)) { submit(query) }
        Row(Modifier.padding(horizontal = ParkGap.page)) {
            if (query.isEmpty() && selected != null) ParkTool(prefs.tr("清空"), R.drawable.close_action) { submit("") }
            val options=sites.filter { r->r.optBoolean("metadataDetail") && (r.optString("key")==initialSource || r.optBoolean("metadataSearch")) &&
                (r.optString("category")==category || category in r.optJSONArray("rankingCategories").strings())}
            if(options.size>1) Box {
                ParkMenuChip(prefs.tr("资料来源"), source != initialSource, { menu = true })
                DropdownMenu(menu,{menu=false}) {for(row in options) DropdownMenuItem(text={Text(row.optString("name"))},onClick={
                    menu=false
                    val key=row.getString("key")
                    if(key!=source){source=key;term=query.trim();id=initialId.takeIf {key==initialSource};results=null;attempt++}
                })}
            }
        }
        when {
            setupError!=null->SourceReadFailure(source,setupError!!,prefs){baseAttempt++}
            current==null->CircularProgressIndicator()
            selected!=null->key(source,selected){OnlineDetail(store,source,selected,seed,true,current,if(source==initialSource)initialImages else images,prefs,sites,
                metadataContext=origin.takeIf {source==initialSource && selected==initialId},openSite={menu=true},openRelated={})}
            error!=null->SourceReadFailure(source,error!!,prefs){attempt++}
            term.isBlank()->Text(prefs.tr("搜索作品资料"))
            results==null->CircularProgressIndicator()
            results!!.isEmpty()->Text(prefs.tr("未找到作品资料"))
            else->LazyColumn {items(results.orEmpty()){row->TextButton(onClick={id=row.getString("id")}){Text(row.getString("code")+" · "+row.getString("title"))}}}
        }
    }
}
