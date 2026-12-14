package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.ProgressStore

@Composable
internal fun SubscriptionSource(store:ProgressStore,prefs:ReaderPreferences,source:String,site:JSONObject,
                                communities:Boolean,close:(()->Unit)?=null) {
    val context=LocalContext.current
    val reader=rememberSiteReader(prefs)
    val scope=rememberCoroutineScope()
    val spec=site.optJSONObject("subscription")
    var input by rememberSaveable { mutableStateOf("") }
    var target by rememberSaveable { mutableStateOf<String?>(null) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var resolving by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var saved by remember { mutableStateOf(emptyList<JSONObject>()) }
    var loadError by remember { mutableStateOf(false) }
    fun open(id:String,label:String) {
        target=JSONObject().put("source",source).put("dimension","posts").put("target",id).put("label",label).toString()
    }
    LaunchedEffect(store,source,revision) {
        loadError=false
        try { saved=withContext(Dispatchers.IO) { JSONArray(store.subscriptionTargets()).objects().filter {
            it.optString("source")==source && it.optString("dimension")=="posts"
        } } } catch(e:CancellationException) { throw e } catch(_:Exception) { loadError=true }
    }
    if(settings) { SourceOptions(source,prefs) { settings=false };return }
    target?.let { SubscriptionContent(store,prefs,JSONObject(it)) { target=null;revision++ };return }
    if(close!=null) BackHandler { close() }
    LazyColumn(Modifier.fillMaxSize().systemBarsPadding().imePadding(),contentPadding=PaddingValues(start=16.dp,end=16.dp,bottom=16.dp),
        verticalArrangement=Arrangement.spacedBy(8.dp)) {
        item {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                if(close!=null) ParkBackButton(prefs, onClick=close)
                ParkBarTitle(if(communities) prefs.tr("社群") else site.optString("name",source))
                IconButton(onClick={settings=true}) { Icon(painterResource(R.drawable.tune),prefs.tr("账号与站点设置")) }
            }
            OutlinedTextField(input,{input=it;error=""},Modifier.fillMaxWidth(),enabled=!resolving,
                singleLine=true,label={ Text(prefs.tr("订阅目标")) },
                supportingText={spec?.optString(if(communities) "communityHint" else "hint")?.takeIf(String::isNotBlank)?.let { Text(prefs.tr(it)) }})
            TextButton(enabled=!resolving,onClick={
                val value=input.trim()
                if(value.isEmpty()) error="请先输入用户名、频道名或主页链接"
                else { resolving=true;error=""
                    scope.launch {
                        try {
                            if(communities) {
                                val normalized=JSONObject(reader.read(context,prefs.proxy) { s,r ->
                                    s.browse(source,BrowseMethod.SUBSCRIPTION_NORMALIZE,JSONArray().put("posts").put(value).toString(),r)
                                })
                                require(normalized.optString("kind")=="community")
                            }
                            val found=JSONObject(reader.read(context,prefs.proxy){ s,r ->
                                s.browse(source,BrowseMethod.SUBSCRIPTION_RESOLVE,JSONArray().put(value).toString(),r)
                            })
                            val id=found.getString("id")
                            require(id.isNotBlank())
                            open(id,found.optString("label",id))
                        } catch(e:CancellationException) { throw e }
                        catch(e:Exception) { error=if(e is IllegalArgumentException) "订阅目标无效" else sourceMessage(e) }
                        finally { resolving=false }
                    }
                }
            }) { Text(prefs.tr(if(resolving) "加载中" else "打开")) }
            if(error.isNotEmpty()) Text(prefs.tr(error))
            if(spec?.optBoolean("joinedTargets")==true) OutlinedButton(onClick={selecting=true}) {
                Text(prefs.tr(if(communities) "已加入频道" else "已加入或已关注"))
            }
            if(loadError) Failure("加载失败",prefs::tr) {revision++}
        }
        if(!communities) items(saved,key={it.getString("id")}) { item ->
            TextButton(onClick={open(item.getString("target"),item.getString("label"))}) {Text(item.getString("label"))}
        }
    }
    if(selecting) JoinedTargetPicker(source,prefs,communities,{selecting=false}) { id,label ->
        selecting=false;open(id,label)
    }
}

@Composable
private fun JoinedTargetPicker(source:String,prefs:ReaderPreferences,communities:Boolean,close:()->Unit,open:(String,String)->Unit) {
    val context=LocalContext.current
    val reader=rememberSiteReader(prefs)
    var input by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var cursor by remember { mutableStateOf<String?>(null) }
    var next by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var applied by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
    val visited=remember(query) { mutableSetOf<String>() }
    LaunchedEffect(source,communities,query,cursor,revision) {
        loading=true;error=""
        try {
            val params=JSONObject().put("mode","page")
            if(communities) params.put("kind","community")
            if(query.isNotEmpty()) params.put("query",query)
            cursor?.let { params.put("cursor",it) }
            val page=JSONObject(reader.read(context,prefs.proxy){s,r ->
                s.browse(source,BrowseMethod.SUBSCRIPTION_TARGETS,JSONArray().put(params).toString(),r)
            })
            val fetched=page.getJSONArray("targets").objects().filter { it.optString("id").isNotBlank() }
            val token=page.optString("cursor").takeUnless { it.isBlank() || page.isNull("cursor") }
            if(cursor==null) visited.clear()
            if(cursor!=null) visited+=cursor!!
            rows=((if(cursor==null) emptyList() else rows)+fetched).distinctBy { it.getString("id") }
            applied=page.optBoolean("queryApplied")
            next=token.takeIf { page.optBoolean("hasNext") && it !in visited }
            if(page.optBoolean("hasNext") && next==null) error="分页链接无效"
        } catch(e:CancellationException) { throw e }
        catch(e:Exception) {error=sourceMessage(e)}
        finally { loading=false }
    }
    val filter=input.trim()
    val visible=rows.filter { (applied && filter.equals(query,true)) || it.optString("id").contains(filter,true) || it.optString("label").contains(filter,true) }
    AlertDialog(onDismissRequest=close,title={Text(prefs.tr("已加入或已关注"))},text={
        Column {
            ParkSearchInput(input,{input=it},prefs.tr("搜索"),Modifier.fillMaxWidth()) {
                query=filter;cursor=null;next=null;revision++
            }
            LazyColumn(Modifier.weight(1f,false)) {
                items(visible,key={it.getString("id")}) { t ->
                    val id=t.getString("id");val label=t.optString("label",id)
                    TextButton(onClick={open(id,label)}) {Text(label)}
                }
                item {
                    if(loading) CircularProgressIndicator()
                    else if(error.isNotBlank()) Failure(error,prefs::tr) {
                        if(error=="分页链接无效") {cursor=null;next=null}
                        revision++
                    }
                    else if(visible.isEmpty()) Text(prefs.tr("没有匹配的频道或作者"))
                    if(!loading && error.isEmpty() && next!=null) TextButton(onClick={cursor=next}) {Text(prefs.tr("加载更多"))}
                }
            }
        }
    },confirmButton={TextButton(onClick=close){Text(prefs.tr("取消"))}})
}
