package com.hentaipark.hentai_park

import android.graphics.Bitmap
import android.os.Message
import android.os.SystemClock
import android.view.KeyEvent
import android.webkit.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.OnlineGame
import java.io.ByteArrayInputStream

private val gameKeys=listOf("←" to KeyEvent.KEYCODE_DPAD_LEFT,"↑" to KeyEvent.KEYCODE_DPAD_UP,
    "↓" to KeyEvent.KEYCODE_DPAD_DOWN,"→" to KeyEvent.KEYCODE_DPAD_RIGHT,"Z" to KeyEvent.KEYCODE_Z,
    "X" to KeyEvent.KEYCODE_X,"Ctrl" to KeyEvent.KEYCODE_CTRL_LEFT,"Space" to KeyEvent.KEYCODE_SPACE,
    "Enter" to KeyEvent.KEYCODE_ENTER,"Esc" to KeyEvent.KEYCODE_ESCAPE)

private class GameKeys {
    var view:WebView?=null
    private val pressed=mutableMapOf<Int,Long>()
    // Chromium 通过 Linux 键盘扫描码生成 DOM KeyboardEvent.code。
    private val scanCodes=mapOf(KeyEvent.KEYCODE_DPAD_LEFT to 105,KeyEvent.KEYCODE_DPAD_UP to 103,
        KeyEvent.KEYCODE_DPAD_DOWN to 108,KeyEvent.KEYCODE_DPAD_RIGHT to 106,KeyEvent.KEYCODE_Z to 44,
        KeyEvent.KEYCODE_X to 45,KeyEvent.KEYCODE_CTRL_LEFT to 29,KeyEvent.KEYCODE_SPACE to 57,
        KeyEvent.KEYCODE_ENTER to 28,KeyEvent.KEYCODE_ESCAPE to 1)
    fun send(code:Int,down:Boolean){
        val browser=view ?: return
        val now=SystemClock.uptimeMillis()
        val start=if(down){if(code in pressed)return;pressed[code]=now;now}else pressed.remove(code) ?: return
        val modifiers=if(KeyEvent.KEYCODE_CTRL_LEFT in pressed)KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0
        browser.requestFocus()
        browser.dispatchKeyEvent(KeyEvent(start,now,if(down)KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,code,0,
            modifiers,android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,scanCodes.getValue(code),0,android.view.InputDevice.SOURCE_KEYBOARD))
    }
    fun release(){pressed.keys.toList().forEach{send(it,false)}}
}

private fun rufflePage(target:OnlineGame):String {
    fun literal(value:String)=JSONObject.quote(value).replace("<","\\u003c")
    return """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0;overflow:hidden;background:black}ruffle-player{display:block;width:100%}</style>
        </head><body><script>
        const config={polyfills:false};
        // 部分 GLES 驱动支持 WebGL2，但顶点着色器的 uniform 上限不足以链接 Ruffle 的 wgpu 着色器。
        const gl=document.createElement('canvas').getContext('webgl2');
        if(gl){
            if(gl.getParameter(gl.MAX_VERTEX_UNIFORM_VECTORS)<=256)config.preferredRenderer='webgl';
            gl.getExtension('WEBGL_lose_context')?.loseContext();
        }
        window.RufflePlayer={config};
        const script=document.createElement('script');script.src=${literal(requireNotNull(target.player()))};
        script.onload=()=>{
            const player=window.RufflePlayer.newest().createPlayer();
            const fit=()=>{player.style.height=window.innerHeight+'px';};
            fit();window.addEventListener('resize',fit);
            document.body.appendChild(player);player.load(${literal(target.movie())});
        };
        document.head.appendChild(script);</script></body></html>"""
}

@Composable
internal fun GameScreen(source:String,work:String,prefs:ReaderPreferences,leave:()->Unit){
    val context=LocalContext.current
    if(!remember{WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)}){
        Text(prefs.tr("请更新 Android System WebView 后重试在线游戏"));return
    }
    var target by remember{mutableStateOf<OnlineGame?>(null)}
    var attempt by remember{mutableIntStateOf(0)}
    var failure by remember{mutableStateOf<String?>(null)}
    LaunchedEffect(source,work,attempt){
        failure=null
        var owned:OnlineGame?=null
        try{
            sourceCall(context,prefs.proxy){s,r->owned=s.onlineGame(source,work,r)}
            target=owned;awaitCancellation()
        }catch(e:CancellationException){throw e}
        catch(e:Exception){failure=sourceMessage(e)}
        finally{target=null;owned?.close()}
    }
    failure?.let{Failure(it,prefs::tr){attempt++};return}
    val game=target ?: run{CircularProgressIndicator();return}
    key(game){Dialog(onDismissRequest=leave,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)){
        GameBrowser(source,game,prefs,leave){failure="游戏加载失败"}
    }}
}

@Composable
private fun GameBrowser(source:String,game:OnlineGame,prefs:ReaderPreferences,leave:()->Unit,failed:()->Unit){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val keys=remember{GameKeys()}
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var ready by remember{mutableStateOf(false)}
    var controls by rememberSaveable{mutableStateOf(false)}
    var menu by remember{mutableStateOf(false)}
    var status by remember{mutableStateOf<String?>(null)}
    var busy by remember{mutableStateOf(false)}
    var selected by remember{mutableStateOf<JSONObject?>(null)}
    var fullscreen by rememberSaveable{mutableStateOf(false)}
    val activity=generateSequence(context){(it as? android.content.ContextWrapper)?.baseContext}.filterIsInstance<android.app.Activity>().firstOrNull()
    val landscape=LocalConfiguration.current.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val window=(LocalView.current.parent as? DialogWindowProvider)?.window
    DisposableEffect(activity){
        val prior=activity?.requestedOrientation
        onDispose{if(prior!=null)activity.requestedOrientation=prior}
    }
    DisposableEffect(window,fullscreen,landscape){
        val bars=window?.let{WindowCompat.getInsetsController(it,it.decorView)}
        val insets=WindowInsetsCompat.Type.systemBars()
        bars?.systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if(fullscreen && landscape)bars?.hide(insets)
        else if(fullscreen){bars?.hide(WindowInsetsCompat.Type.statusBars());bars?.show(WindowInsetsCompat.Type.navigationBars())}
        else bars?.show(insets)
        onDispose{bars?.show(insets)}
    }
    val initial=remember(game){game.url()}
    val flash=remember(game){game.player()?.let{rufflePage(game).toByteArray()}}
    fun save(action:suspend (WebView)->Unit){
        val view=keys.view ?: return
        if(busy || !ready)return
        busy=true;status=null
        scope.launch{
            try{action(view)}
            catch(e:CancellationException){throw e}
            catch(_:Exception){status="游戏存档操作失败"}
            finally{busy=false}
        }
    }
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")){uri->
        if(uri!=null)save{view->
            val bytes=gameSnapshot(view,source,game).toString().toByteArray()
            require(bytes.size<=gameSaveLimit)
            withContext(Dispatchers.IO){requireNotNull(context.contentResolver.openOutputStream(uri,"wt")).use{it.write(bytes)}}
            status="已导出游戏存档"
        }
    }
    val importFile=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null)save{
            val data=withContext(Dispatchers.IO){
                requireNotNull(context.contentResolver.openInputStream(uri)).use{input->
                    val out=java.io.ByteArrayOutputStream();val buf=ByteArray(16384)
                    while(true){val n=input.read(buf);if(n<0)break;require(out.size()+n<=gameSaveLimit);out.write(buf,0,n)}
                    JSONObject(out.toString("UTF-8"))
                }
            }
            validateGameSave(data,source,game);selected=data
        }
    }
    DisposableEffect(lifecycle){
        val observer=LifecycleEventObserver{_,event->
            when(event){
                Lifecycle.Event.ON_PAUSE->{keys.release();keys.view?.onPause()}
                Lifecycle.Event.ON_RESUME->keys.view?.onResume()
                else->Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose{lifecycle.removeObserver(observer);keys.release()}
    }
    LaunchedEffect(prefs.proxy) { withContext(Dispatchers.IO) { WebViewProxy.apply(prefs.proxy) } }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).safeDrawingPadding()){
        AndroidView(modifier=Modifier.fillMaxSize(),factory={ctx->
            WebView(ctx).apply{
                val browser=this
                WebViewCompat.setProfile(this,game.profileName())
                installChallengeInput(this)
                settings.apply{
                    javaScriptEnabled=true;domStorageEnabled=true;allowContentAccess=false;allowFileAccess=false
                    mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW;setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically=false
                }
                WebViewCompat.getProfile(this).cookieManager.setAcceptThirdPartyCookies(this,false)
                setDownloadListener{_,_,_,_,_->}
                webChromeClient=object:WebChromeClient(){
                    override fun onPermissionRequest(request:PermissionRequest)=request.deny()
                    override fun onCreateWindow(view:WebView?,dialog:Boolean,gesture:Boolean,result:Message?)=false
                }
                webViewClient=object:WebViewClient(){
                    override fun shouldOverrideUrlLoading(view:WebView,req:WebResourceRequest)=
                        !(req.url.toString()=="about:blank" && !req.isForMainFrame || (!req.isForMainFrame && isCloudflareChallengeResource(req.url.toString())) || game.allowsDocument(req.url.toString()))
                    override fun shouldInterceptRequest(view:WebView,req:WebResourceRequest):WebResourceResponse?{
                        val url=req.url.toString()
                        if(flash!=null && req.isForMainFrame && url==initial)
                            return WebResourceResponse("text/html","UTF-8",ByteArrayInputStream(flash))
                        val frame=req.isForMainFrame || req.requestHeaders.any{(k,v)->k.equals("Sec-Fetch-Dest",true) && v in setOf("iframe","frame","embed","object")}
                        val allowed=try{if(!req.isForMainFrame && isCloudflareChallengeResource(url)) true else if(frame)game.allowsDocument(url) else game.allowsResource(url)}
                            catch(_:IllegalStateException){false}
                        return if(allowed)null else WebResourceResponse("text/plain","UTF-8",403,"Blocked",emptyMap(),ByteArrayInputStream(byteArrayOf()))
                    }
                    override fun onPageStarted(view:WebView,url:String,icon:Bitmap?){ready=false;keys.release();if(!game.allowsDocument(url)){view.stopLoading();failed()}}
                    override fun onPageFinished(view:WebView,url:String){ready=view==keys.view && view.url==url && game.allowsDocument(url); if(ready) observeChallengeInput(view,url){view==keys.view && game.allowsDocument(url)}}
                    override fun onReceivedError(view:WebView,request:WebResourceRequest,error:WebResourceError){if(request.isForMainFrame)failed()}
                    override fun onRenderProcessGone(view:WebView,detail:RenderProcessGoneDetail):Boolean{failed();return true}
                }
                keys.view=browser;loadUrl(initial)
            }
        },onRelease={view->
            keys.release();keys.view=null
            view.webViewClient=WebViewClient();view.webChromeClient=null;view.stopLoading();view.onPause();view.removeAllViews();view.destroy()
        })
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(MaterialTheme.colorScheme.surface.copy(alpha=.92f))){
        if(controls)Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())){
            for((label,code) in gameKeys)Box(Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp).semantics{
                role=Role.Button;contentDescription=label;onClick{keys.send(code,true);keys.send(code,false);true}
            }.pointerInput(code){detectTapGestures(onPress={
                keys.send(code,true);try{tryAwaitRelease()}finally{keys.send(code,false)}
            })},contentAlignment=Alignment.Center){Text(label)}
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())){
            ParkBackButton(prefs, onClick = leave)
            ParkTool(prefs.tr(if (fullscreen) "退出全屏" else "全屏")) { fullscreen = !fullscreen }
            ParkTool(prefs.tr(if (landscape) "竖屏" else "横屏"), enabled = activity != null) {
                keys.release();fullscreen=true
                activity?.requestedOrientation=if(landscape)android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            ParkTool(prefs.tr(if (controls) "隐藏虚拟按键" else "显示虚拟按键")) { keys.release(); controls = !controls }
            Box{
                ParkTool(prefs.tr("游戏存档"), enabled = ready && !busy) { menu = true }
                DropdownMenu(menu,{menu=false}){
                    DropdownMenuItem(text={Text(prefs.tr("导出游戏存档（仅 localStorage）"))},onClick={menu=false;export.launch("hentaipark-game-save.json")})
                    DropdownMenuItem(text={Text(prefs.tr("导入游戏存档（仅 localStorage）"))},onClick={menu=false;importFile.launch(arrayOf("application/json","text/plain"))})
                }
            }
        }
        status?.let{Text(prefs.tr(it))}
        }
    }
    selected?.let{data->AlertDialog(onDismissRequest={selected=null},title={Text(prefs.tr("导入游戏存档"))},
        text={Text(prefs.tr("将替换此游戏的 localStorage；IndexedDB 存档不包含在内。导入前会保留当前数据。"))},confirmButton={TextButton(onClick={
            selected=null;save{view->importGameSave(context,view,source,game,data);status="已导入游戏存档"}
        }){Text(prefs.tr("导入"))}},dismissButton={TextButton(onClick={selected=null}){Text(prefs.tr("取消"))}})}
}
