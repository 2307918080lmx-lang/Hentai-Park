package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

private val punctuation=Regex("""[\s_\-:：/\\.,，。!?！？()（）\[\]【】]""")
private fun identity(text:String)=text.lowercase().replace(punctuation,"")

@Composable
internal fun RankingWorkInfo(store:ProgressStore,prefs:ReaderPreferences,board:RankingBoard,row:JSONObject,
                             candidates:List<JSONObject>,preferred:String) {
    val context=LocalContext.current
    val reader=rememberSiteReader(prefs)
    val sites=candidates.sortedBy { if(it.optString("key")==board.source) 0 else 1 }
    val pinned=preferred.takeIf { key->sites.any { it.optString("key")==key } }
    var choice by rememberSaveable { mutableStateOf(pinned ?: sites.firstOrNull()?.getString("key")) }
    val current=sites.find{it.getString("key")==choice}
    if(current==null){Text(prefs.tr("未找到作品资料"),Modifier.padding(16.dp));return}
    val source=current.getString("key")
    val own=source==board.source
    val opensOwn=own && !board.definition.optString("feed").isNullOrBlank() && board.kind=="work"
    val metadata=!opensOwn && current.optBoolean("metadataDetail") && (own || current.optBoolean("metadataSearch"))
    val query=row.optString("keyword").trim().ifEmpty {row.optString("title")}
    var results by remember(source){mutableStateOf<List<JSONObject>?>(null)}
    var failure by remember(source){mutableStateOf<String?>(null)}
    var retry by remember(source){mutableIntStateOf(0)}
    var selected by rememberSaveable(source){mutableStateOf<String?>(null)}
    var automatic by rememberSaveable(source){mutableStateOf(false)}
    LaunchedEffect(source,retry) {
        failure=null;results=null
        if(own && (opensOwn || metadata)){
            selected=if(opensOwn)row.optString("workId").ifBlank {row.getString("id")} else row.getString("id")
            automatic=true
            return@LaunchedEffect
        }
        try {
            val args=if(metadata) JSONArray().put(query).put(JSONObject().put("category",board.category))
                else JSONArray().put(JSONObject().put("keyword",query).put("page",1))
            val raw=reader.read(context,prefs.proxy){s,r->s.browse(source,
                if(metadata) BrowseMethod.METADATA_SEARCH else BrowseMethod.SEARCH,args.toString(),r)}
            val rows=if(metadata) JSONArray(raw).objects() else JSONObject(raw).optJSONArray("items").objects()
            results=rows
            val title=identity(row.optString("title"))
            val code=identity(query)
            val exact=rows.filter { item ->
                (title.isNotEmpty() && identity(item.optString("title"))==title) ||
                    (code.isNotEmpty() && (identity(item.optString("code"))==code || (!metadata && identity(item.optString("id"))==code)))
            }.singleOrNull()
            if(exact!=null){selected=exact.getString("id");automatic=true}
            else if(rows.isEmpty() && pinned==null) sites.getOrNull(sites.indexOf(current)+1)?.let { choice=it.getString("key") }
        } catch(e:CancellationException){throw e} catch(e:Exception){failure=sourceMessage(e)}
    }
    val id=selected
    BackHandler(id!=null && !automatic){selected=null}
    if(id!=null){
        val origin=if(own && metadata)JSONObject().put("board",board.key).also{
            row.optString("url").takeIf(String::isNotBlank)?.let { url->it.put("url",url) }
        } else null
        key(source,id){SiteBrowser(store,prefs,source,id,results?.find{it.optString("id")==id},
            metadataView=metadata,metadataContext=origin){}}
        return
    }
    Text(row.optString("title"),Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.titleLarge)
    failure?.let{SourceReadFailure(source,it,prefs){retry++};return}
    val rows=results ?: run{CircularProgressIndicator();return}
    LazyColumn {
        item { Text(prefs.tr(if(rows.isEmpty())"未找到作品资料" else "选择作品"),Modifier.padding(horizontal = ParkGap.page, vertical = ParkGap.m)) }
        items(rows){item->ListItem(headlineContent={Text(item.optString("title"))},supportingContent={Text(item.optString("code").ifBlank{item.optString("id")})},
            modifier=Modifier.clickable {selected=item.getString("id");automatic=false})}
        if(pinned==null)items(sites.filter{it.getString("key")!=source}){site->
            TextButton(onClick={choice=site.getString("key")}) { Text(site.optString("name")) }
        }
    }
}
