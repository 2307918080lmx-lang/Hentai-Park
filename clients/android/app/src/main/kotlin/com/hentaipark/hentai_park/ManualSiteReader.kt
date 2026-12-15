package com.hentaipark.hentai_park

import android.content.Context
import android.graphics.Bitmap
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.park_ffi.*
import java.io.ByteArrayInputStream
import java.net.URI
import kotlin.coroutines.resume

internal class ManualSiteReader {
    internal enum class Decision { DISMISS, REVIEWED, READ_AGAIN }
    internal class Prompt(val page: ManualRead, val answer: CompletableDeferred<Decision>)
    private val queue = Mutex()
    private val verifiedAtByOrigin = mutableMapOf<String, Long>()
    private val dismissedAtByOrigin = mutableMapOf<String, Long>()
    var prompt by mutableStateOf<Prompt?>(null)
        private set

    private fun originKey(url: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        "$scheme://$host"
    }.getOrNull()

    suspend fun read(context: Context, proxy: String, load: (SourceService, Request) -> BrowseResult): String {
        return resolve(context, proxy, interactive = true) { deliver ->
            sourceCall(context, proxy) { service, request -> deliver(load(service, request)) }
        }
    }

    suspend fun homePage(
        context: Context, proxy: String, source: String, arguments: String, interactive: Boolean,
    ): String = resolve(context, proxy, interactive) { deliver ->
        var page: HomeFeedPage? = null
        try {
            HomeFeedQueue.run({ page?.canRetry() == true }) {
                sourceCall(context, proxy) { service, request ->
                    val current = page ?: service.homeFeedPage(source, arguments, request).also { page = it }
                    deliver(current.read(request))
                }
            }
        } finally {
            page?.close()
        }
    }

    private suspend fun resolve(
        context: Context, proxy: String, interactive: Boolean,
        load: suspend ((BrowseResult) -> Unit) -> Unit,
    ): String {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        var result: BrowseResult? = null
        try {
            // Assign before returning from IO so cancellation can't leak the confirmation handle.
            load { result = it }
            result?.content?.let { return it }
            val page = checkNotNull(result?.confirmation)
            if (!interactive) throw SourceFailure.ConfirmationRequired()
            val origin = originKey(page.url())
            val decision = queue.withLock {
                if (origin != null) {
                    val verifiedAt = verifiedAtByOrigin[origin]
                    if (verifiedAt != null && verifiedAt >= startedAt && page.canReadAgain()) {
                        return@withLock Decision.READ_AGAIN
                    }
                    val dismissedAt = dismissedAtByOrigin[origin]
                    if (dismissedAt != null && dismissedAt >= startedAt) {
                        return@withLock Decision.DISMISS
                    }
                }
                val ask = Prompt(page, CompletableDeferred())
                prompt = ask
                val choice = try { ask.answer.await() } finally { prompt = null }
                val now = android.os.SystemClock.elapsedRealtime()
                if (origin != null) {
                    when (choice) {
                        Decision.READ_AGAIN -> verifiedAtByOrigin[origin] = now
                        Decision.DISMISS -> dismissedAtByOrigin[origin] = now
                        Decision.REVIEWED -> {}
                    }
                }
                choice
            }
            if (decision != Decision.READ_AGAIN) throw ManualReadDismissed(decision == Decision.REVIEWED)
            return sourceCall(context, proxy) { _, request -> page.readAgain(request) }
        } finally {
            result?.confirmation?.close()
        }
    }
}

internal class ManualReadDismissed(val reviewed: Boolean) : Exception()

internal fun isCloudflareChallengeResource(raw: String): Boolean = runCatching {
    val uri = URI(raw)
    uri.scheme.equals("https", true) &&
        uri.host.equals("challenges.cloudflare.com", true) &&
        uri.rawUserInfo == null &&
        uri.port in listOf(-1, 443)
}.getOrDefault(false)

@Composable
internal fun rememberSiteReader(prefs: ReaderPreferences): ManualSiteReader {
    val reader = remember { ManualSiteReader() }
    reader.prompt?.let { ask ->
        key(ask) {
            var visiting by remember { mutableStateOf(false) }
            if (visiting) {
                val mayRead = remember { ask.page.canReadAgain() }
                ManualSitePage(ask.page.url(), prefs, if (mayRead) "重新读取原内容" else "完成",
                    cancel = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) },
                    finish = { ask.answer.complete(if (mayRead) ManualSiteReader.Decision.READ_AGAIN else ManualSiteReader.Decision.REVIEWED) },
                    confirmation = ask.page.takeIf { mayRead })
            } else AlertDialog(
                onDismissRequest = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) },
                title = { Text(prefs.tr("去确认")) },
                text = { Text(URI(ask.page.url()).host) },
                confirmButton = { TextButton(onClick = { visiting = true }) { Text(prefs.tr("打开原站")) } },
                dismissButton = { TextButton(onClick = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) }) { Text(prefs.tr("取消")) } },
            )
        }
    }
    return reader
}

internal fun streamFailure(route: PlaybackSession?): SourceFailure? = try {
    route?.checkStream()
    null
} catch (problem: SourceFailure) { problem }

/** Offer the same isolated site window to a foreground reader or player. */
@Composable
internal fun SourceRetry(source: String, prefs: ReaderPreferences, problem: SourceFailure?,
                         message: String, original: PlaybackConfirmation? = null, retry: () -> Unit) {
    if (problem !is SourceFailure.ConfirmationRequired) {
        Failure(problem?.let(::sourceMessage) ?: message, prefs::tr, retry)
        return
    }
    val context = LocalContext.current
    var visiting by remember(source, problem) { mutableStateOf(false) }
    var failure by remember(source, problem) { mutableStateOf<String?>(null) }
    var page by remember(source, problem) { mutableStateOf<PlaybackConfirmation?>(null) }
    Column {
        Text(prefs.tr(failure ?: sourceMessage(problem)))
        TextButton(enabled = !visiting, onClick = { visiting = true }) { Text(prefs.tr("去确认")) }
        TextButton(enabled = !visiting, onClick = retry) { Text(prefs.tr("重试")) }
    }
    LaunchedEffect(source, problem, visiting, prefs.proxy, original) {
        if (!visiting || original != null) return@LaunchedEffect
        var grant: PlaybackConfirmation? = null
        try {
            sourceCall(context, prefs.proxy) { service, request ->
                grant = service.playbackConfirmation(source, request)
            }
            page = grant
            awaitCancellation()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure = sourceMessage(e); visiting = false }
        finally {
            page = null
            grant?.session?.close()
        }
    }
    if (visiting) (original ?: page)?.let { ticket ->
        ManualSitePage(ticket.url, prefs, "重新读取原内容",
            cancel = { visiting = false },
            finish = { visiting = false; retry() }, playback = ticket)
    }
}

@Composable
internal fun ManualSitePage(address: String, prefs: ReaderPreferences, action: String, cancel: () -> Unit,
                            finish: () -> Unit, confirmation: ManualRead? = null,
                            playback: PlaybackConfirmation? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val host = remember(address) { URI(address).host }
    val supported = remember {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
            ((confirmation == null && playback == null) || WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
    }
    var failure by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var profile by remember { mutableStateOf<String?>(null) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var session by remember { mutableStateOf<SiteDocumentSession?>(null) }
    var committing by remember { mutableStateOf(false) }
    fun allowed(raw: String): Boolean = try {
        val uri = URI(raw)
        uri.scheme.equals("https", true) && uri.host.equals(host, true) &&
            uri.rawUserInfo == null && uri.port in listOf(-1, 443)
    } catch (_: Exception) { false }

    LaunchedEffect(web, confirmation, playback, prefs.proxy) {
        val view = web ?: return@LaunchedEffect
        if (!withContext(Dispatchers.IO) { WebViewProxy.apply(prefs.proxy) }) {
            failure = true
            return@LaunchedEffect
        }
        if (confirmation == null && playback == null) {
            view.loadUrl(address)
            return@LaunchedEffect
        }
        var window: SiteDocumentSession? = null
        try {
            if (confirmation != null) {
                sourceCall(context, prefs.proxy) { _, request -> window = confirmation.session(request) }
            }
            val grant = checkNotNull(playback?.session ?: window)
            grant.userAgent()?.let { view.settings.userAgentString = it }
            val cookies = WebViewCompat.getProfile(view).cookieManager
            val rows = withContext(Dispatchers.IO) { grant.forWebview() }
            for ((url, header) in rows) {
                if (!allowed(url)) continue
                check(suspendCancellableCoroutine { done ->
                    cookies.setCookie(url, header) { if (done.isActive) done.resume(it) }
                })
            }
            if (!grant.active()) { failure = true; return@LaunchedEffect }
            session = grant
            view.loadUrl(address, grant.requestHeaders())
            awaitCancellation()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure = true }
        finally { session = null; window?.close() }
    }

    fun confirm() {
        if (confirmation == null && playback == null) { finish(); return }
        val view = web ?: return
        val grant = session ?: return
        val sameSite = view.url?.takeIf(::allowed) ?: return
        if (!loaded || failure || committing || confirmation?.canReadAgain() == false || !grant.active()) return
        committing = true
        scope.launch {
            try {
                val cookieInfo = view.siteSessionCookies(sameSite)
                val userAgent = view.settings.userAgentString
                if (loaded && view.url == sameSite) {
                    withContext(Dispatchers.IO) { grant.finishVerification(sameSite, cookieInfo, userAgent) }
                    finish()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure = true }
            finally { committing = false }
        }
    }

    Dialog(onDismissRequest = { if (!committing) cancel() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Text(host, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
                if (!supported || failure) {
                    Text(prefs.tr(if (supported) "站点加载失败，请重试" else "当前设备无法隔离此站点的浏览器会话"),
                        Modifier.weight(1f).padding(16.dp))
                } else AndroidView(factory = {
                    WebView(it).apply {
                        try {
                            profile = PlayerProfiles.open(this, siteConfirmation = true)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.setSupportMultipleWindows(true)
                            WebViewCompat.getProfile(this).cookieManager.setAcceptThirdPartyCookies(this, false)
                            setDownloadListener { _, _, _, _, _ -> }
                            webChromeClient = object : WebChromeClient() {
                                override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                            }
                            webViewClient = object : WebViewClient() {
                                // 主文档错误可能先于首次 onPageStarted 到达。只在新的主文档请求发出时清除该地址的结果。
                                private val failedDocuments = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                                private fun document(url: String) = url.substringBefore('#')
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val url = request.url.toString()
                                    return !(allowed(url) || (!request.isForMainFrame && isCloudflareChallengeResource(url)))
                                }
                                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                    val url = request.url.toString()
                                    if (request.isForMainFrame) failedDocuments.remove(document(url))
                                    val allowResource = allowed(url) || (!request.isForMainFrame && isCloudflareChallengeResource(url))
                                    return if (allowResource) null
                                    else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                                }
                                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                    loaded = false
                                    if (!allowed(url)) { view.stopLoading(); failure = true }
                                }
                                override fun onPageFinished(view: WebView, url: String) {
                                    val documentUrl = document(url)
                                    loaded = allowed(url) && !failure && documentUrl == view.url?.let(::document) && documentUrl !in failedDocuments
                                }
                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) failure = true
                                }
                                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                    if (request.isForMainFrame) { failedDocuments.add(document(request.url.toString())); loaded = false }
                                }
                                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                    failure = true
                                    return true
                                }
                            }
                            web = this
                        } catch (_: RuntimeException) { failure = true }
                    }
                }, onRelease = { view ->
                    if (web === view) web = null
                    view.webViewClient = WebViewClient()
                    view.webChromeClient = null
                    view.stopLoading()
                    view.destroy()
                    profile?.let { PlayerProfiles.release(it, context.applicationContext) }
                }, modifier = Modifier.fillMaxWidth().weight(1f))
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = !committing, onClick = cancel) { Text(prefs.tr("取消")) }
                    Button(enabled = loaded && !failure && !committing, onClick = ::confirm) { Text(prefs.tr(action)) }
                }
            }
        }
    }
}
