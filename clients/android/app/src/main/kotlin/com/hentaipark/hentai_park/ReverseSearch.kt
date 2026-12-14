package com.hentaipark.hentai_park

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebSettings
import androidx.webkit.WebViewCompat
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.ReverseQuery

private data class MatchPage(val rows:List<JSONObject> = emptyList(),val busy:Boolean=true,
    val problem:String?=null,val more:Boolean=false,val cancelled:Boolean=false)

internal data class BrowserReversePending(val key:String,val query:ReverseQuery,val picture:SearchPicture)

@Composable
internal fun BrowserReversePage(
    pending:BrowserReversePending,
    prefs:ReaderPreferences,
    cancel:()->Unit,
    complete:(String,String)->Unit,
){
    val context=LocalContext.current
    var posted by remember(pending){mutableStateOf(false)}
    var failed by remember(pending){mutableStateOf(false)}
    var sent by remember(pending){mutableStateOf(false)}
    var profile by remember(pending){mutableStateOf<String?>(null)}
    var proxyReady by remember(pending, prefs.proxy) { mutableStateOf(false) }
    LaunchedEffect(pending, prefs.proxy) {
        val proxy = prefs.proxy
        proxyReady = withContext(Dispatchers.IO) { WebViewProxy.apply(proxy) }
        if (!proxyReady) failed = true
    }
    val pageUrl=pending.query.browserUrl() ?: return
    val uploadUrl=pending.query.browserUploadUrl() ?: return
    val field=pending.query.browserFileField() ?: return
    val resultPath=pending.query.browserResultPath() ?: return
    val resultQuery=pending.query.browserResultQuery() ?: return
    // The upload host is validated separately against the plugin domains in ReverseQuery.
    // Permit only the declared upload endpoint in addition to the original document scope.
    fun allowed(raw:String):Boolean=try{
        val u=Uri.parse(raw); val host=u.host ?: return false
        u.scheme.equals("https",true) && (u.port==-1 || u.port==443) &&
            u.userInfo==null && (raw==uploadUrl || host==Uri.parse(pageUrl).host || host.endsWith("."+(Uri.parse(pageUrl).host ?: "")))
    }catch(_:Exception){false}
    Dialog(onDismissRequest=cancel,properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false)){
        Surface(Modifier.fillMaxSize()){
            Column(Modifier.fillMaxSize().systemBarsPadding()){
                Text(prefs.tr("图片反搜上传"),Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.titleMedium)
                if(failed) Text(prefs.tr("反搜页面加载失败，请重试"),Modifier.padding(16.dp))
                else if (proxyReady) AndroidView(factory={ctx->
                    WebView(ctx).apply{
                        try{
                            profile=PlayerProfiles.open(this)
                            installChallengeInput(this)
                            settings.javaScriptEnabled=true
                            settings.domStorageEnabled=true
                            settings.allowFileAccess=false
                            settings.allowContentAccess=false
                            settings.mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            WebViewCompat.getProfile(this).cookieManager.setAcceptThirdPartyCookies(this,false)
                            webViewClient=object:WebViewClient(){
                                private var generation = 0L
                                override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest)=!allowed(request.url.toString()) && !(!request.isForMainFrame && (request.url.toString() == "about:blank" || isCloudflareChallengeResource(request.url.toString())))
                                override fun onPageStarted(view:WebView,url:String,icon:Bitmap?){
                                    generation++
                                    if(!allowed(url)){view.stopLoading();failed=true}
                                }
                                override fun onPageFinished(view:WebView,url:String){
                                    if(!allowed(url)){failed=true;return}
                                    if (view.url != url) return
                                    processDocument(view, url)
                                }
                                private fun processDocument(view:WebView,url:String){
                                    val document = generation
                                    val currentDocument = { !failed && view.isAttachedToWindow && generation == document && allowed(view.url.orEmpty()) }
                                    observeChallengeInput(view,url,currentDocument)
                                    waitForChallengeDocument(view,url,currentDocument) {
                                    val finalUrl = view.url ?: return@waitForChallengeDocument
                                    val current=Uri.parse(finalUrl)
                                    val isResult=current.path==resultPath && !current.getQueryParameter(resultQuery).isNullOrBlank()
                                    if(isResult && posted && !sent){
                                        sent=true
                                        view.evaluateJavascript("document.documentElement.outerHTML"){encoded->
                                            try{
                                                val html=org.json.JSONTokener(encoded).nextValue() as? String ?: throw IllegalStateException()
                                                if(html.toByteArray(Charsets.UTF_8).size>4*1024*1024) throw IllegalStateException()
                                                complete(finalUrl,html)
                                            }catch(_:Exception){failed=true}
                                        }
                                    }else if(!posted && current.host==Uri.parse(pageUrl).host){
                                        posted=true
                                        val bytes = pending.picture.png
                                        val encoded = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                                        val script = """
                                            (() => {
                                              if (location.href !== ${JSONObject.quote(finalUrl)}) return false;
                                              const raw = atob(${JSONObject.quote(encoded)});
                                              const data = new Uint8Array(raw.length);
                                              for (let i = 0; i < raw.length; i++) data[i] = raw.charCodeAt(i);
                                              const form = document.createElement('form');
                                              form.method = 'POST';
                                              form.enctype = 'multipart/form-data';
                                              form.action = ${JSONObject.quote(uploadUrl)};
                                              const field = document.createElement('input');
                                              field.type = 'file';
                                              field.name = ${JSONObject.quote(field)};
                                              const transfer = new DataTransfer();
                                              transfer.items.add(new File([data], 'image.png', {type:'image/png'}));
                                              field.files = transfer.files;
                                              form.append(field);
                                              form.hidden = true;
                                              document.body.append(form);
                                              HTMLFormElement.prototype.submit.call(form);
                                              return true;
                                            })()
                                        """.trimIndent()
                                        evaluateJavascript(script) { value ->
                                            if (currentDocument() && value != "true") failed = true
                                        }
                                    }
                                    }
                                }
                                override fun onReceivedError(view:WebView,request:WebResourceRequest,error:android.webkit.WebResourceError){if(request.isForMainFrame)failed=true}
                                override fun onRenderProcessGone(view:WebView,detail:android.webkit.RenderProcessGoneDetail):Boolean{failed=true;return true}
                            }
                            loadUrl(pageUrl)
                        }catch(_:RuntimeException){failed=true}
                    }
                },onRelease={view->
                    view.webViewClient=WebViewClient();view.stopLoading();view.destroy()
                    profile?.let{PlayerProfiles.release(it,context.applicationContext)}
                },modifier=Modifier.weight(1f).fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(8.dp),horizontalArrangement=Arrangement.End){
                    TextButton(onClick=cancel){Text(prefs.tr("取消"))}
                }
            }
        }
    }
}

@Composable
private fun ReverseMatchImage(store: ProgressStore, prefs: ReaderPreferences, source: String,
                              url: String, label: String, modifier: Modifier) {
    val context = LocalContext.current
    var image by remember(source, url) { mutableStateOf<Bitmap?>(null) }
    var failure by remember(source, url) { mutableStateOf(false) }
    var retry by remember(source, url) { mutableIntStateOf(0) }
    var preview by remember(source, url) { mutableStateOf(false) }
    LaunchedEffect(source, url, prefs.proxy, retry) {
        failure = false
        image = null
        try {
            image = if (url.startsWith("data:", ignoreCase = true)) withContext(Dispatchers.IO) {
                require(url.length <= 524288)
                val bytes = android.util.Base64.decode(url.substringAfter(','), android.util.Base64.DEFAULT)
                sampledBitmap(bytes, 2048)
            } else sourceCall(context, prefs.proxy) { service, request ->
                service.sourceImages(source, store, request).use { images ->
                    images.load(url, request).use { asset ->
                        readPreviewBitmap(asset.path(), null) ?: run { asset.invalidate(); throw java.io.IOException() }
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure = true }
    }
    val bitmap = image
    Box(modifier, contentAlignment = Alignment.Center) {
        when {
            failure -> TextButton(onClick = { retry++ }) { Text(prefs.tr("图片加载失败，点击重试")) }
            bitmap == null -> CircularProgressIndicator(Modifier.size(24.dp))
            else -> Image(bitmap.asImageBitmap(), label, Modifier.fillMaxSize().clickable { preview = true })
        }
    }
    if (preview && bitmap != null) Dialog(onDismissRequest = { preview = false }) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.8f)) {
                IconButton(onClick = { preview = false }, modifier = Modifier.align(Alignment.End)) {
                    Icon(androidx.compose.ui.res.painterResource(R.drawable.close_action), prefs.tr("关闭"))
                }
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    ArticleBitmap(bitmap, label, true, maxScale = 4f)
                }
            }
        }
    }
}

internal fun sampledBitmap(bytes: ByteArray, limit: Int): Bitmap {
    val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    require(opts.outWidth > 0 && opts.outHeight > 0)
    val edge = maxOf(opts.outWidth, opts.outHeight)
    opts.inSampleSize = 1
    while (edge / opts.inSampleSize > limit) opts.inSampleSize *= 2
    opts.inJustDecodeBounds = false
    return requireNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
}

@Composable
private fun ReverseHistoryDialog(store: ProgressStore, prefs: ReaderPreferences,
                                 close: () -> Unit, restore: (SearchPicture, Set<String>) -> Unit) {
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<uniffi.park_ffi.ReverseHistory?>(null) }
    var entries by remember { mutableStateOf(emptyList<JSONObject>()) }
    var version by remember { mutableIntStateOf(0) }
    var pendingClear by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    DisposableEffect(snapshot) { val held = snapshot; onDispose { held?.close() } }
    LaunchedEffect(version) {
        var next: uniffi.park_ffi.ReverseHistory? = null
        try {
            withContext(Dispatchers.IO) { next = store.reverseHistory() }
            val rows = withContext(Dispatchers.Default) { JSONArray(requireNotNull(next).entries()).objects() }
            entries = rows
            snapshot = next
            next = null
            error = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
        finally { next?.close() }
    }
    fun remove(ids: List<String>) {
        if (busy) return
        busy = true
        scope.launch {
            try { withContext(Dispatchers.IO) { store.removeReverseImages(ids) }; version++ }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { busy = false }
        }
    }
    if (pendingClear != null) AlertDialog(onDismissRequest = { pendingClear = null },
        title = { Text(prefs.tr("清空反搜历史")) },
        confirmButton = { TextButton(onClick = { pendingClear?.let(::remove); pendingClear = null }) { Text(prefs.tr("清空")) } },
        dismissButton = { TextButton(onClick = { pendingClear = null }) { Text(prefs.tr("取消")) } })
    else AlertDialog(onDismissRequest = close, title = { Text(prefs.tr("反搜历史")) }, text = {
        Column {
            if (error) Failure("加载失败", prefs::tr) { version++ }
            else if (snapshot == null) CircularProgressIndicator()
            else if (entries.isEmpty()) Text(prefs.tr("暂无反搜历史"))
            val current = snapshot
            if (current != null) LazyColumn(Modifier.heightIn(max = 440.dp)) {
                items(entries, key = { it.getString("id") }) { row ->
                    val id = row.getString("id")
                    val thumb by produceState<Bitmap?>(null, current, id) {
                        value = withContext(Dispatchers.IO) { try { sampledBitmap(current.picture(id), 128) } catch (_: Exception) { null } }
                    }
                    val date = remember(row) {
                        albumDay(row.optString("time"))?.let {
                            java.text.DateFormat.getDateInstance().apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(it))
                        } ?: row.optString("time")
                    }
                    ListItem(headlineContent = { Text(date) },
                        supportingContent = { Text(prefs.tr("载入图片后可重新搜索")) },
                        leadingContent = { thumb?.let { Image(it.asImageBitmap(), null, Modifier.size(48.dp)) } },
                        trailingContent = { IconButton(enabled = !busy, onClick = { remove(listOf(id)) }) {
                            Icon(androidx.compose.ui.res.painterResource(R.drawable.close_action), prefs.tr("删除"))
                        } }, modifier = Modifier.clickable(enabled = !busy) {
                            busy = true
                            scope.launch {
                                try {
                                    val image = withContext(Dispatchers.IO) { encodeSearchPicture(sampledBitmap(current.picture(id), 2048)) }
                                    val sources = row.getJSONArray("sources")
                                    restore(image, (0 until sources.length()).map { sources.getString(it) }.toSet())
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { error = true }
                                finally { busy = false }
                            }
                        })
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text(prefs.tr("返回")) } },
       dismissButton = { TextButton(enabled = !busy && entries.isNotEmpty(), onClick = {
           pendingClear = entries.map { it.getString("id") }
       }) { Text(prefs.tr("清空")) } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReverseSearch(store:ProgressStore,prefs:ReaderPreferences,catalog:List<JSONObject>){
    val resultList=androidx.compose.foundation.lazy.rememberLazyListState()
    val services=remember(catalog){catalog.filter{it.optBoolean("reverse")}}
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var picture by remember{mutableStateOf<SearchPicture?>(null)}
    var preparing by remember{mutableStateOf(false)}
    var pictureError by remember{mutableStateOf(false)}
    var clipboardError by remember { mutableStateOf(false) }
    var historyError by remember { mutableStateOf(false) }
    var historyOpen by remember { mutableStateOf(false) }
    var preparation by remember{mutableStateOf<Job?>(null)}
    var crop by remember{mutableStateOf(false)}
    var keyword by remember{mutableStateOf<String?>(null)}
    var selected by remember{mutableStateOf(emptySet<String>())}
    val pages=remember{mutableStateMapOf<String,MatchPage>()}
    val handles=remember{mutableMapOf<String,ReverseQuery>()}
    val jobs=remember{mutableMapOf<String,Job>()}
    val permits=remember{Semaphore(4)}
    var revision by remember{mutableIntStateOf(0)}
    val browsers=remember { mutableStateListOf<BrowserReversePending>() }
    var visibleEngine by rememberSaveable { mutableStateOf<String?>(null) }
    var showErrors by remember { mutableStateOf(false) }
    fun cancel() {
        revision++
        jobs.values.forEach { it.cancel() };jobs.clear()
        browsers.forEach { it.query.close() };browsers.clear()
        for ((key,page) in pages.toMap()) if(page.busy) pages[key]=page.copy(busy=false,cancelled=true)
    }
    fun clear(){
        cancel()
        handles.values.forEach{it.close()};handles.clear();pages.clear()
        visibleEngine=null;showErrors=false
    }
    DisposableEffect(Unit){onDispose{
        jobs.values.forEach { it.cancel() }
        browsers.forEach { it.query.close() }
        handles.values.forEach { it.close() }
    }}
    fun prepare(load:()->SearchPicture){
        preparation?.cancel();preparing=true;pictureError=false;clipboardError=false
        preparation=scope.launch{
            try{val next=withContext(Dispatchers.IO){load()};clear();picture=next}
            catch(e:CancellationException){throw e}catch(_:Exception){pictureError=true}
            finally{if(isActive)preparing=false}
        }
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()){uri->
        if(uri!=null)prepare{readSearchPicture(context.contentResolver,uri)}
    }
    fun select(keys:Set<String>){clear();selected=keys}
    fun fetch(key:String,more:Boolean=false){
        val image=picture ?: return
        val epoch=revision
        val continuation=handles[key]
        val old=pages[key] ?: MatchPage()
        if(jobs[key]?.isActive==true)return
        pages[key]=old.copy(busy=true,problem=null,cancelled=false)
        jobs[key]=scope.launch{
            var fresh:ReverseQuery?=null
            try{
                val (json,hasMore)=permits.withPermit{
                    sourceCall(context,prefs.proxy){service,request->
                        if(more)requireNotNull(continuation).all(request) to false
                        else {
                            val result=service.reverseImage(key,image.png,request)
                            fresh=result
                            if(result.browserUrl()!=null) null to false else result.preview() to result.hasMore()
                        }
                    }
                }
                if(epoch==revision){
                    if(json==null) {
                        browsers+=BrowserReversePending(key,requireNotNull(fresh),image)
                        fresh=null
                        return@launch
                    }
                    val rows=JSONArray(json).objects()
                    fresh?.let{handles.put(key,it)?.close();fresh=null}
                    pages[key]=MatchPage(rows,busy=false,more=hasMore)
                }
            }catch(e:CancellationException){throw e}catch(e:Exception){
                val problem=if(e is uniffi.park_ffi.SourceFailure.Unsupported)"反搜服务返回无效数据" else sourceMessage(e)
                if(epoch==revision)pages[key]=old.copy(busy=false,problem=problem)
            }finally{fresh?.close()}
        }
    }
    browsers.firstOrNull()?.let { active ->
        key(active.query) {
            BrowserReversePage(active,prefs,cancel={
                browsers.remove(active);active.query.close()
                pages[active.key]=MatchPage(busy=false,cancelled=true)
            }) { url,html ->
                browsers.remove(active)
                val epoch=revision
                jobs[active.key]=scope.launch(start=CoroutineStart.UNDISPATCHED) {
                    var parsed:ReverseQuery?=null
                    try {
                        sourceCall(context,prefs.proxy){_,request->parsed=active.query.browserResult(url,html,request)}
                        val result=requireNotNull(parsed)
                        if(epoch==revision) {
                            val rows=JSONArray(result.preview()).objects()
                            pages[active.key]=MatchPage(rows,busy=false,more=result.hasMore())
                            handles.put(active.key,result)?.close();parsed=null
                        }
                    } catch(e:CancellationException){throw e}
                    catch(e:Exception){if(epoch==revision) pages[active.key]=MatchPage(busy=false,problem=sourceMessage(e))}
                    finally{parsed?.close();active.query.close()}
                }
            }
        }
        return
    }
    BackHandler(keyword!=null){keyword=null}
    keyword?.let{
        AggregateSearch(store,prefs,catalog.filter{it.optBoolean("search") && !it.optBoolean("metadata")},it,referenceSites=catalog)
        return
    }
    if(crop)picture?.let{original->CropPicture(original.bitmap,prefs,{crop=false}){bitmap->
        crop=false;prepare{encodeSearchPicture(bitmap)}
    }}
    if(services.isEmpty()){Text(prefs.tr("没有启用的反搜服务"));return}
    val tr: (String) -> String = prefs::tr
    if (historyOpen) ReverseHistoryDialog(store, prefs, { historyOpen = false }) { restored, keys ->
        clear()
        picture = restored
        selected = keys.intersect(services.map { it.getString("key") }.toSet())
        pictureError = false
        clipboardError = false
        historyOpen = false
    }
    LazyColumn(state=resultList,contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
        item{
            Column{
                picture?.let{Image(it.bitmap.asImageBitmap(),tr("待反搜图片"),Modifier.fillMaxWidth().heightIn(max=220.dp)
                    .clickable{picker.launch("image/*")})}
                FlowRow {
                    ParkTool(tr("选择图片"), R.drawable.album_action) { picker.launch("image/*") }
                    TextButton(enabled = !preparing, onClick = {
                        val manager = context.getSystemService(android.content.ClipboardManager::class.java)
                        val clip = manager?.primaryClip
                        val uri = if (clip != null && clip.itemCount > 0 && clip.description.hasMimeType("image/*"))
                            clip.getItemAt(0).uri?.takeIf { it.scheme == "content" } else null
                        if (uri == null) clipboardError = true else prepare { readSearchPicture(context.contentResolver, uri) }
                    }) { Text(tr("粘贴图片")) }
                    ParkTool(tr("反搜历史"), R.drawable.restore_order, enabled = !preparing && pages.values.none { it.busy }) { historyOpen = true }
                    if(picture!=null){
                        TextButton(onClick={crop=true}){Text(tr("裁剪图片"))}
                        TextButton(onClick={preparation?.cancel();preparing=false;picture=null;clear()}){Text(tr("移除图片"))}
                    }
                }
                if(preparing)LinearProgressIndicator(Modifier.fillMaxWidth())
                if(pictureError)Text(tr("图片无法处理"))
                if(clipboardError)Text(tr("剪贴板没有可粘贴的图片"))
                if(historyError)Text(tr("保存失败，请重试"))
            }
        }
        item{Row(verticalAlignment=Alignment.CenterVertically){
            Text(tr("选择服务（可多选）"),Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
            val all=services.map{it.getString("key")}.toSet()
            TextButton(onClick={select(if(selected.containsAll(all))emptySet() else all)}){Text(tr(if(selected.containsAll(all))"取消全选" else "全选"))}
        }}
        for((group,name) in listOf("general" to "通用","gallery" to "本子","anime" to "里番","jav" to "JAV")){
            val members=services.filter{it.optString("reverseCategory","general")==group}
            if(members.isEmpty())continue
            val keys=members.map{it.getString("key")}.toSet()
            item{Row(verticalAlignment=Alignment.CenterVertically){
                Text(tr(name),Modifier.weight(1f),style=MaterialTheme.typography.titleSmall)
                TextButton(onClick={select(if(selected.containsAll(keys))selected-keys else selected+keys)}){Text(tr(if(selected.containsAll(keys))"取消全选" else "全选"))}
            }}
            items(members){site->
                val key=site.getString("key")
                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(key in selected,role=Role.Checkbox,
                    onValueChange={select(if(it)selected+key else selected-key)}),verticalAlignment=Alignment.CenterVertically){
                    Checkbox(key in selected,null);Text(site.optString("name",key),Modifier.padding(start=12.dp))
                }
            }
        }
        item{
            Text(tr("点击搜索后，图片会上传至所选服务；请勿上传私人或敏感图片"))
            Row{
                Button(enabled=picture!=null && selected.isNotEmpty() && !preparing && pages.values.none{it.busy},
                    onClick={
                        val image = picture ?: return@Button
                        val keys = selected.toList()
                        clear()
                        historyError = false
                        if (!prefs.incognito) scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    val time = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", java.util.Locale.ROOT).format(java.util.Date())
                                    store.rememberReverseImage(image.png, keys, time)
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { historyError = true }
                        }
                        keys.forEach { fetch(it) }
                    }){Text(tr("开始反搜"))}
                if(pages.values.any{it.busy})TextButton(onClick=::cancel){Text(tr("取消"))}
            }
        }
        val withResults=services.filter { pages[it.getString("key")]?.rows?.isNotEmpty()==true }
        val active=visibleEngine?.takeIf { key->withResults.any { it.getString("key")==key } } ?: withResults.firstOrNull()?.getString("key")
        val errors=services.filter { pages[it.getString("key")]?.problem!=null }
        if(errors.isNotEmpty()) item {
            TextButton(onClick={showErrors=true}) { Text(prefs.tr("{count} 个站点搜索失败",mapOf("count" to errors.size.toString()))) }
            if(showErrors) AlertDialog(onDismissRequest={showErrors=false},title={Text(tr("加载失败"))},text={LazyColumn {
                items(errors) { site ->
                    val key=site.getString("key")
                    Text(site.optString("name",key))
                    pages[key]?.let { page -> page.problem?.let { message ->
                        Failure(message,tr){showErrors=false;fetch(key,page.more)}
                    } }
                }
            }},confirmButton={TextButton(onClick={showErrors=false}) {Text(tr("返回"))}})
        }
        if(withResults.isNotEmpty()) item {
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                for(site in withResults) {
                    val key=site.getString("key")
                    ParkTab(site.optString("name",key), key == active) { visibleEngine = key }
                }
            }
        }
        for(site in services){
            val key=site.getString("key");val page=pages[key] ?: continue
            if(key!=active && (page.rows.isNotEmpty() || page.problem!=null)) continue
            item{Text(site.optString("name",key),style=MaterialTheme.typography.titleMedium)}
            items(page.rows){row->
                Column{
                    Text(row.getString("title"),style=MaterialTheme.typography.titleSmall)
                    if(!row.isNull("similarity"))Text(tr("相似度 {score}%").replace("{score}",row.get("similarity").toString()))
                    if(row.optBoolean("uncertain"))Text(tr("服务标记为低可信候选，请核对"))
                    if(row.optString("description").isNotBlank())Text(row.getString("description"))
                    val pictures = row.optJSONArray("images").objects()
                    if (pictures.isNotEmpty()) {
                        val cols = minOf(3, pictures.size)
                        for (line in pictures.chunked(cols)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (picture in line) {
                                val url = picture.getString("url")
                                val label = picture.optString("label").ifBlank { row.getString("title") }
                                ReverseMatchImage(store, prefs, key, url, label, Modifier.weight(1f).height(96.dp))
                            }
                            repeat(cols - line.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                    row.optJSONObject("details")?.takeIf { it.length()>0 }?.let { details ->
                        key(row) { ReverseDetail(tr("原站信息"),details,tr) }
                    }
                    Row{
                        if(row.optString("keyword").isNotBlank())TextButton(onClick={keyword=row.getString("keyword")}){Text(tr("搜索资源"))}
                        reverseWebUri(row.optString("url"))?.let { uri ->
                            TextButton(onClick={openReverseWebLink(context,uri,tr("无法打开原站"))}) {
                                Text(tr("打开原站"))
                            }
                        }
                    }
                }
            }
            item{when{
                page.busy->LinearProgressIndicator(Modifier.fillMaxWidth())
                page.problem!=null->Failure(page.problem,tr){fetch(key,page.more)}
                page.more->TextButton(onClick={fetch(key,true)}){Text(tr("查看全部结果"))}
                page.cancelled->Text(tr("已取消"))
                page.rows.isEmpty()->Text(tr("服务未返回候选结果"))
            }}
        }
    }
}


private fun reverseWebUri(value: String): Uri? = Uri.parse(value).takeIf {
    it.scheme in setOf("https", "http") && !it.host.isNullOrEmpty() && it.userInfo == null
}

private fun openReverseWebLink(context: Context, uri: Uri, failure: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, failure, Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun ReverseDetail(label:String,value:Any?,tr:(String)->String) {
    val entries=when(value) {
        is JSONObject -> value.keys().asSequence().map { it to value.opt(it) }.toList()
        is JSONArray -> (0 until value.length()).map { (it+1).toString() to value.opt(it) }
        else -> emptyList()
    }
    if(entries.isEmpty()) {
        val text=value?.toString().orEmpty()
        val uri=remember(text) { reverseWebUri(text) }
        val context=LocalContext.current
        if(uri!=null) {
            TextButton(onClick={openReverseWebLink(context,uri,tr("无法打开原站"))}) {Text("$label · $text")}
        } else androidx.compose.foundation.text.selection.SelectionContainer {Text("$label · $text")}
        return
    }
    var expanded by remember(value) { mutableStateOf(false) }
    TextButton(onClick={expanded=!expanded}) {Text(label)}
    if(expanded) Column(Modifier.padding(start=12.dp)) {
        for ((name,item) in entries) key(name) { ReverseDetail(name,item,tr) }
    }
}
