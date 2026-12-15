package com.hentaipark.hentai_park

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.SiteDocumentSession
import java.io.ByteArrayInputStream
import java.net.URI
import kotlin.coroutines.resume

internal fun WebView.siteSessionCookies(address: String): List<String> {
    val host = requireNotNull(URI(address).host)
    val manager = WebViewCompat.getProfile(this).cookieManager
    return CookieManagerCompat.getCookieInfo(manager, address).map { header ->
        // Chromium 会在 host-only 条目中写入无前导点的 Domain。导入时恢复其主机范围。
        header.split(';').filterIndexed { index, field ->
            val hostOnlyDomain = field.substringBefore('=').trim().equals("domain", ignoreCase = true) &&
                field.substringAfter('=', "").trim().equals(host, ignoreCase = true)
            index == 0 || !hostOnlyDomain
        }.joinToString(";")
    }
}

@Composable
internal fun SiteDocumentPage(source:String,site:JSONObject,address:String,login:Boolean,prefs:ReaderPreferences,back:()->Unit,completed:()->Unit=back) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val supported=remember { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
        (!login || WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) }
    val authHosts=remember(site,login){if(login) site.optJSONObject("account")?.optJSONArray("loginDomains").strings() else emptyList()}
    var attempt by remember {mutableIntStateOf(0)}
    var session by remember {mutableStateOf<SiteDocumentSession?>(null)}
    var failure by remember {mutableStateOf(false)}
    var loaded by remember {mutableStateOf(false)}
    var checking by remember {mutableStateOf(false)}
    var hasRequestHeaders by remember { mutableStateOf(false) }
    var notice by remember {mutableStateOf<String?>(null)}
    var main by remember {mutableStateOf<WebView?>(null)}
    var popup by remember {mutableStateOf<WebView?>(null)}
    var profile by remember {mutableStateOf<String?>(null)}
    var external by remember {mutableStateOf<String?>(null)}
    var page by remember {mutableStateOf(address)}
    var parentReady by remember { mutableStateOf(false) }
    var parentFailed by remember { mutableStateOf(false) }
    var popupClosed by remember { mutableIntStateOf(0) }
    val exit by rememberUpdatedState(back)
    LaunchedEffect(source,address,attempt,prefs.proxy){
        var acquired:SiteDocumentSession?=null
        failure=false;notice=null;loaded=false
        parentReady=false;parentFailed=false
        if(!supported)return@LaunchedEffect
        try {
            sourceCall(context,prefs.proxy){s,r->acquired=s.siteDocument(source,address,login,r)}
            val grant=requireNotNull(acquired);session=grant
            while(grant.active()){delay(350)}
            failure=true
        } catch(e:CancellationException){throw e}
        catch(_:Exception){failure=true}
        finally{session=null;acquired?.close()}
    }
    val grant=session
    fun siteUrl(raw:String):Boolean=runCatching {
        grant?.allows(raw)==true && allowedSiteDocument(URI(raw),site)
    }.getOrDefault(false)
    fun permitted(raw:String):Boolean {
        if(siteUrl(raw))return true
        return login && grant?.active()==true && runCatching {
            allowedSiteDocument(URI(raw),JSONObject().put("domains",org.json.JSONArray(authHosts)))
        }.getOrDefault(false)
    }
    fun closePopup(){
        val previous=popup
        popup=null
        previous?.stopLoading()
        page=main?.url ?: address
        failure=parentFailed
        loaded=parentReady && siteUrl(page)
        if (loaded && login) popupClosed++
    }
    fun shutdown(view:WebView){
        view.webChromeClient=null;view.webViewClient=WebViewClient()
        view.stopLoading();view.destroy()
    }
    fun setup(view:WebView,child:Boolean) {
        view.settings.apply {
            javaScriptEnabled=true;domStorageEnabled=true
            allowFileAccess=false;allowContentAccess=false
            mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(login)
            javaScriptCanOpenWindowsAutomatically=false
        }
        WebViewCompat.getProfile(view).cookieManager.setAcceptThirdPartyCookies(view,false)
        view.setDownloadListener{_,_,_,_,_->}
        view.webViewClient=object:WebViewClient(){
            override fun shouldOverrideUrlLoading(v:WebView,req:WebResourceRequest):Boolean {
                val raw=req.url.toString()
                if (req.isForMainFrame && req.isRedirect && hasRequestHeaders &&
                    !req.url.host.equals(Uri.parse(address).host, true)) return true
                if(permitted(raw) || (!req.isForMainFrame && isCloudflareChallengeResource(raw)))return false
                if(!login && req.isForMainFrame && req.hasGesture() && webAddress(raw)!=null) external=raw
                return true
            }
            override fun shouldInterceptRequest(v:WebView,req:WebResourceRequest):WebResourceResponse? {
                val raw = req.url.toString()
                val allowResource = runCatching { permitted(raw) }.getOrDefault(false) ||
                    (!req.isForMainFrame && isCloudflareChallengeResource(raw))
                if(allowResource) return null
                return WebResourceResponse("text/plain","utf-8",403,"Blocked",emptyMap(),ByteArrayInputStream(byteArrayOf()))
            }
            override fun onPageStarted(v:WebView,url:String,icon:Bitmap?){
                if(child && url=="about:blank")return
                if(!permitted(url)){v.stopLoading();return}
                if (!child) { parentReady=false;parentFailed=false }
                if(child || popup==null){loaded=false;failure=false;page=url;notice=null}
            }
            override fun onPageFinished(v:WebView,url:String){
                if(v.url!=url || !permitted(url))return
                if (!child && !parentFailed) parentReady=true
                if ((child || popup==null) && !failure) {page=url;loaded=true}
            }
            fun pageFailed() {
                if (!child) { parentFailed=true;parentReady=false }
                if (child || popup==null) { failure=true;loaded=false }
            }
            override fun onReceivedError(v:WebView,req:WebResourceRequest,e:WebResourceError){if(req.isForMainFrame)pageFailed()}
            override fun onReceivedHttpError(v:WebView,req:WebResourceRequest,r:WebResourceResponse){if(req.isForMainFrame)pageFailed()}
            override fun onRenderProcessGone(v:WebView,detail:RenderProcessGoneDetail):Boolean{pageFailed();return true}
        }
        view.webChromeClient=object:WebChromeClient(){
            override fun onPermissionRequest(req:PermissionRequest){req.deny()}
            override fun onCreateWindow(v:WebView,dialog:Boolean,gesture:Boolean,result:Message):Boolean{
                if(!login || !gesture || child || popup!=null || !siteUrl(v.url.orEmpty()))return false
                val transport=result.obj as? WebView.WebViewTransport ?: return false
                val name=profile ?: return false
                val next=WebView(context)
                WebViewCompat.setProfile(next,name)
                setup(next,true);popup=next;loaded=false;failure=false
                transport.webView=next;result.sendToTarget()
                return true
            }
            override fun onCloseWindow(v:WebView){if(v===popup)closePopup()}
        }
    }
    LaunchedEffect(main,grant,prefs.proxy){
        val view=main ?: return@LaunchedEffect
        val current=grant ?: return@LaunchedEffect
        try {
            check(withContext(Dispatchers.IO) { WebViewProxy.apply(prefs.proxy) })
            current.userAgent()?.let { view.settings.userAgentString = it }
            val manager=WebViewCompat.getProfile(view).cookieManager
            val rows=withContext(Dispatchers.IO){current.forWebview()}
            for(row in rows){
                val ok=suspendCancellableCoroutine<Boolean>{ cont->manager.setCookie(row.address,row.header){if(cont.isActive)cont.resume(it)} }
                check(ok)
            }
            val headers = current.requestHeaders()
            hasRequestHeaders = headers.isNotEmpty()
            if(current.active())view.loadUrl(address, headers)
        } catch(e:CancellationException){throw e}
        catch(_:Exception){failure=true}
    }
    fun checkLogin(reportFailure:Boolean=true){
        val view=(popup ?: main) ?: return
        val current=grant ?: return
        val actual=view.url ?: return
        if(checking || !loaded || failure || !siteUrl(actual))return
        fun stillActive() = (popup ?: main)===view && view.url==actual && loaded && !failure && current.active()
        checking=true;notice=null
        scope.launch {
            try {
                val cookieInfo=view.siteSessionCookies(actual)
                val userAgent = view.settings.userAgentString
                if(!stillActive())return@launch
                val status=sourceCall(context,prefs.proxy){s,r->
                    current.finishVerification(actual, cookieInfo, userAgent)
                    HomeSnapshots.invalidate(context, source)
                    s.siteAccount(source,r)
                }
                if(stillActive() && status.loggedIn)completed()
                else if(reportFailure && stillActive()) notice="尚未识别到登录，请确认网页显示账号后点击完成；如有验证提示，请先完成验证"
            } catch(e:CancellationException){throw e}
            catch(_:Exception){if(reportFailure && stillActive())notice="站点加载失败，请重试"}
            finally{checking=false}
        }
    }
    LaunchedEffect(popupClosed) {
        if (popupClosed>0 && popup==null && login) checkLogin(reportFailure=false)
    }
    fun navigateBack() {
        val view=popup ?: main
        when {
            view!=null && view.canGoBack() -> view.goBack()
            popup!=null -> closePopup()
            else -> exit()
        }
    }
    Dialog(onDismissRequest=::navigateBack,properties=DialogProperties(usePlatformDefaultWidth=false)){
        Surface(Modifier.fillMaxSize()){
            Column(Modifier.fillMaxSize().safeDrawingPadding()){
                Row {
                    ParkBackButton(prefs, onClick = ::navigateBack)
                    ParkTool(prefs.tr("刷新"), R.drawable.refresh_action, enabled = !checking && supported) { if(failure)attempt++ else (popup ?: main)?.reload() }
                    if(login)TextButton(enabled=loaded && !checking && !failure && siteUrl(page),onClick={checkLogin()}){Text(prefs.tr("完成"))}
                    else TextButton(enabled=loaded,onClick={external=page}){Text(prefs.tr("在浏览器中打开"))}
                }
                notice?.let{Text(prefs.tr(it))}
                if(!supported) Text(prefs.tr("当前设备无法隔离此站点的浏览器会话"))
                else if(failure) Failure("站点加载失败，请重试",prefs::tr){attempt++}
                else if(grant==null) CircularProgressIndicator()
                else key(grant) {Box(Modifier.weight(1f).fillMaxWidth()){
                    AndroidView(factory={ctx->WebView(ctx).also {view->
                        profile=PlayerProfiles.open(view,true);setup(view,false);main=view
                    }},onRelease={view->
                        if(main===view)main=null
                        val name=WebViewCompat.getProfile(view).name
                        shutdown(view);PlayerProfiles.release(name,context.applicationContext)
                    },modifier=Modifier.fillMaxSize())
                    val child=popup
                    if(child!=null) key(child){AndroidView(factory={child},onRelease={v->if(popup===v)popup=null;shutdown(v)},modifier=Modifier.fillMaxSize())}
                }}
            }
        }
    }
    external?.let {raw->
        AlertDialog(onDismissRequest={external=null},title={Text(prefs.tr("在浏览器中打开"))},text={Text(Uri.parse(raw).host.orEmpty())},
            dismissButton={TextButton(onClick={external=null}){Text(prefs.tr("取消"))}},confirmButton={TextButton(onClick={
                external=null
                try{context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(raw)))}
                catch(_:android.content.ActivityNotFoundException){notice="无法打开链接"}
            }){Text(prefs.tr("打开"))}})
    }
}
