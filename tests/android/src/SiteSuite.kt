package com.hentaipark.hentai_park

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.WebSettings
import androidx.compose.ui.platform.ComposeView
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// This class and the instrumentation manifest are compiled only in the dedicated debug APK.
class SiteSuite : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(args: Bundle) {
        arguments = args
        start()
    }

    override fun onStart() {
        try {
            check(targetContext.packageName.endsWith(".sitetests"))
            check(arguments.getString("adult") == "yes")
            val filterKeys = arguments.getString("keys").orEmpty()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val workers = (arguments.getString("concurrency")?.toIntOrNull() ?: 3).coerceIn(1, 4)
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            runBlocking {
                val prefs = withTimeout(60000) {
                    withContext(Dispatchers.Main) {
                        while (activity.preferences == null || !activity.hasWindowFocus()) delay(250)
                        check(WebSettings.getDefaultUserAgent(activity).isNotBlank())
                        check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
                        check(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
                        check(WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
                        checkNotNull(activity.preferences).also { it.confirm() }
                    }
                }
                check(prefs.confirmed && prefs.proxy.isEmpty())
                val service = AndroidSources.get(activity, prefs.proxy)
                val index = activity.assets.open("sources/index.json").bufferedReader().use {
                    JSONObject(it.readText()).getJSONArray("sources")
                }
                val selected = (0 until index.length()).filter { n ->
                    filterKeys.isEmpty() || index.getJSONObject(n).getString("key") in filterKeys
                }
                val disabled = withContext(Dispatchers.IO) {
                    Request().use { r ->
                        JSONObject(service.pluginRegistry(r)).getJSONArray("sources").rows()
                            .filter { !it.optBoolean("enabled", true) }
                            .map { it.text("key") }
                            .toSet()
                    }
                }
                val events = ConcurrentHashMap<String, MutableSet<AndroidSources.Event>>()
                AndroidSources.observer = { key, event -> events[key]?.add(event) }
                val queue = java.util.concurrent.ConcurrentLinkedQueue(selected)
                val timer = Executors.newSingleThreadScheduledExecutor()
                val overlayMutex = Mutex()
                try {
                    // At most one in-flight step per site. Match the Android browser's pool.
                    List(workers) {
                        launch(Dispatchers.IO) {
                            while (true) {
                                val n = queue.poll() ?: break
                                val key = index.getJSONObject(n).getString("key")
                                val trace = ConcurrentHashMap.newKeySet<AndroidSources.Event>()
                                events[key] = trace
                                val probe = Probe(
                                    service, prefs.store, key, key in disabled,
                                    trace, timer, activity, prefs, overlayMutex
                                )
                                val startedAt = SystemClock.elapsedRealtime()
                                try { probe.run() }
                                catch (_: Exception) { probe.result.put("runner", "ERROR") }
                                finally {
                                    events.remove(key)
                                    AndroidSources.clearSource(key)
                                }
                                val elapsedSec = ((SystemClock.elapsedRealtime() - startedAt + 500L) / 1000L).coerceAtLeast(0L)
                                probe.result.put("elapsed", elapsedSec)
                                // Only an index, elapsed seconds, and enumerated outcomes cross the ADB boundary.
                                sendStatus(1, Bundle().apply {
                                    putString("park", "$n " + probe.result.toString())
                                })
                            }
                        }
                    }.joinAll()
                } finally {
                    timer.shutdownNow()
                    AndroidSources.observer = null
                }
            }
            finish(-1, Bundle().apply { putString("suite", "COMPLETE") })
        } catch (t: Throwable) {
            finish(0, Bundle().apply {
                putString("suite", "ABORTED")
                putString("reason", t.javaClass.simpleName)
            })
        }
    }
}

private class Outcome(val code: String) : Exception()
private fun requireData(value: Boolean) { if (!value) throw Outcome("EMPTY") }
private fun JSONArray?.rows() = if (this == null) emptyList() else
    (0 until length()).mapNotNull { optJSONObject(it) }
private fun JSONObject.items() = optJSONArray("items").rows() +
    optJSONArray("sections").rows().flatMap { it.optJSONArray("items").rows() }
private fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key).trim()

private val STOPWORDS = setOf(
    "the", "and", "for", "with", "from", "this", "that", "have", "your", "into", "over",
    "part", "chapter", "episode", "vol", "volume", "post", "danbooru", "gelbooru", "story", "video"
)

private val CJK_REGEX = Regex("[\\u3040-\\u30FF\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uAC00-\\uD7AF]")
private val WORD_REGEX = Regex("[\\p{L}\\p{N}_-]+")

private fun collectTags(obj: JSONObject?): List<String> {
    val arr = obj?.optJSONArray("tags") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { idx ->
        when (val item = arr.opt(idx)) {
            is String -> item.trim()
            is JSONObject -> item.text("keyword").ifEmpty { item.text("name") }
            else -> ""
        }.takeIf { it.isNotEmpty() }
    }
}

private fun collectAuthors(obj: JSONObject?): List<String> {
    val arr = obj?.optJSONArray("authors") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { idx ->
        when (val item = arr.opt(idx)) {
            is String -> item.trim()
            is JSONObject -> item.text("name")
            else -> ""
        }.takeIf { it.isNotEmpty() }
    }
}

private fun buildSearchKeywords(items: List<JSONObject>, row: JSONObject, detail: JSONObject?, siteKey: String): List<String> {
    val out = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    val lowerSite = siteKey.lowercase()
    fun add(raw: String, allowNumeric: Boolean = false) {
        val value = raw.trim()
        if (value.length < 2 || value.length > 40) return
        if (!allowNumeric && value.all { it.isDigit() }) return
        val lower = value.lowercase()
        if (lower == lowerSite || lower in STOPWORDS) return
        if (seen.add(lower)) out.add(value)
    }

    // 1. Prefer work/catalog code first (JAV / metadata / catalog plugins search by code reliably).
    for (src in listOfNotNull(detail, row)) {
        add(src.text("workCode"), allowNumeric = false)
        add(src.text("code"), allowNumeric = false)
    }
    // 2. Include at most one structured tag (preserves underscores for boorus & tag-default sites
    //    without crowding out code/author/title fallbacks when genres aren't full-text searchable).
    val beforeTag = out.size
    for (tag in collectTags(detail) + collectTags(row)) {
        add(tag)
        if (out.size > beforeTag) break
    }
    // 3. Include at most one structured author.
    val beforeAuthor = out.size
    for (author in collectAuthors(detail) + collectAuthors(row)) {
        add(author)
        if (out.size > beforeAuthor) break
    }
    // 4. Non-numeric title tokens across detail, selected row, and top feed items.
    for (src in (listOfNotNull(detail, row) + items.take(5))) {
        val title = src.text("title").ifEmpty { src.text("name") }
        if (title.isEmpty()) continue
        for (match in WORD_REGEX.findAll(title)) {
            val token = match.value.trim('_', '-')
            if (token.length < 2 || token.none { it.isLetter() }) continue
            if (CJK_REGEX.containsMatchIn(token)) {
                // Short 2-4 char CJK prefix hits far more reliably than 12-char full headlines.
                val trimmed = if (token.length > 4) token.take(4) else token
                add(trimmed)
                if (trimmed.length > 2) add(trimmed.take(2))
            } else {
                add(token.take(16))
            }
            if (out.size >= 6) break
        }
        if (out.size >= 6) break
    }
    if (out.isEmpty()) out.add("test")
    return out
}

private class Probe(
    val service: SourceService,
    val store: ProgressStore,
    val key: String,
    val wasDisabled: Boolean,
    val trace: MutableSet<AndroidSources.Event>,
    val timer: java.util.concurrent.ScheduledExecutorService,
    val activity: MainActivity,
    val prefs: ReaderPreferences,
    val overlayMutex: Mutex,
) {
    val result = JSONObject()

    private fun classifyException(e: Exception): String = when (e) {
        is Outcome -> e.code
        is SourceFailure.LoginRequired -> "LOGIN"
        is SourceFailure.ConfirmationRequired -> "MANUAL"
        is SourceFailure.Network, is SourceFailure.Connection -> "NETWORK"
        is SourceFailure.Dns -> "DNS"
        is SourceFailure.FirewallBlocked -> "FIREWALL"
        is SourceFailure.AccessDenied -> "DENIED"
        is SourceFailure.Timeout, is SourceFailure.ReceiveTimeout -> "TIMEOUT"
        is SourceFailure.Cancelled -> "CANCELLED"
        is SourceFailure.Unsupported -> "UNSUPPORTED"
        is SourceFailure.Unavailable -> "UNAVAILABLE"
        is SourceFailure.Configuration -> "CONFIG"
        is SourceFailure.Parse, is org.json.JSONException -> "PARSE"
        is SourceFailure.Limit -> "LIMIT"
        is SourceFailure.Storage, is StorageException -> "STORAGE"
        is SocketTimeoutException -> "TIMEOUT"
        is IOException -> "NETWORK"
        else -> "ERROR"
    }

    private fun <T> step(
        name: String,
        timeoutSec: Long = 75L,
        retryOnTransient: Boolean = true,
        action: (Request) -> T,
    ): T? {
        trace.clear()
        var value: T? = null
        var netRetried = false
        var status = "ERROR"
        val attempts = if (retryOnTransient) 2 else 1
        for (attempt in 0 until attempts) {
            status = try {
                Request().use { request ->
                    val expiry = timer.schedule({ request.cancel() }, timeoutSec, TimeUnit.SECONDS)
                    try { value = action(request) } finally { expiry.cancel(false) }
                }
                "OK"
            } catch (e: Exception) {
                classifyException(e)
            }
            if (status == "OK") break
            if (attempt + 1 < attempts && status in setOf("NETWORK", "TIMEOUT")) {
                netRetried = true
                continue
            }
            break
        }
        val flags = AndroidSources.Event.entries.filter { it in trace }.map { it.name }.toMutableList()
        if (netRetried) flags.add("NET_RETRY")
        result.put(name, if (flags.isEmpty()) status else "$status/${flags.joinToString("+")}")
        return value
    }

    private fun browse(r: Request, method: BrowseMethod, vararg args: Any): String {
        val response = service.browse(key, method, JSONArray(args.toList()).toString(), r)
        response.confirmation?.let {
            it.close()
            throw Outcome("MANUAL")
        }
        return response.content ?: throw Outcome("EMPTY")
    }

    private fun decode(image: PageImage) = image.use {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(it.path(), options)
        requireData(options.outWidth > 0 && options.outHeight > 0)
        if (options.outWidth.toLong() * options.outHeight > 16_000_000) throw Outcome("LIMIT")
        val bitmap = BitmapFactory.decodeFile(it.path()) ?: throw Outcome("DECODE")
        bitmap.recycle()
    }

    private fun browserResult(query: ReverseQuery, picture: SearchPicture, request: Request) =
        runBlocking {
            overlayMutex.withLock {
                val (url, html) = withContext(Dispatchers.Main) {
                    val deferred = CompletableDeferred<Pair<String, String>>()
                    val host = activity.findViewById<ViewGroup>(android.R.id.content)
                    val view = ComposeView(activity)
                    val pending = BrowserReversePending(key, query, picture)
                    try {
                        view.setContent {
                            BrowserReversePage(pending, prefs, { deferred.cancel() }) { u, h ->
                                deferred.complete(u to h)
                            }
                        }
                        host.addView(view)
                        withTimeoutOrNull(55_000) { deferred.await() } ?: throw Outcome("TIMEOUT")
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main) {
                            host.removeView(view)
                            view.disposeComposition()
                        }
                    }
                }
                withContext(Dispatchers.IO) { query.browserResult(url, html, request) }
            }
        }

    private fun verifyWebVideo(target: WebPlayback) {
        trace.add(AndroidSources.Event.WEBVIEW)
        val outcome = runBlocking {
            overlayMutex.withLock {
                withContext(Dispatchers.Main) {
                    val state = CompletableDeferred<String>()
                    val host = activity.findViewById<ViewGroup>(android.R.id.content)
                    val view = ComposeView(activity)
                    try {
                        view.setContent {
                            WebVideo(
                                target = target,
                                source = key,
                                prefs = prefs,
                                savedPosition = null,
                                savedPaused = false,
                                onPosition = { pos, _ ->
                                    if (pos.isFinite() && pos >= 0.0) state.complete("OK")
                                },
                                onFullscreen = {},
                                onFailure = { state.complete("FAIL") },
                            )
                        }
                        host.addView(view)
                        withTimeoutOrNull(20_000L) { state.await() }
                    } finally {
                        withContext(NonCancellable + Dispatchers.Main) {
                            host.removeView(view)
                            view.disposeComposition()
                            runCatching { target.close() }
                        }
                    }
                }
            }
        }
        when (outcome) {
            "OK" -> return
            "FAIL" -> throw Outcome("UNAVAILABLE")
            else -> throw Outcome("WEB_ONLY")
        }
    }

    private fun fetchLoopback(route: PlaybackSession, urlStr: String, range: String?, maxBytes: Int): Pair<String, ByteArray> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 25_000
            requestMethod = "GET"
            if (range != null) setRequestProperty("Range", range)
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                route.checkStream()
                throw Outcome(if (code == 403) "DENIED" else "UNAVAILABLE")
            }
            val contentType = conn.contentType.orEmpty().lowercase()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            conn.inputStream.use { input ->
                var total = 0
                while (total < maxBytes) {
                    val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
            }
            contentType to out.toByteArray()
        } catch (e: IOException) {
            route.checkStream()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    private fun verifyPlayback(route: PlaybackSession) {
        val entryUrl = route.localUrl()
        requireData(entryUrl.isNotBlank())
        val isHls = entryUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        if (!isHls) {
            val (_, bytes) = fetchLoopback(route, entryUrl, "bytes=0-65535", 65536)
            requireData(bytes.isNotEmpty())
            return
        }
        val (_, entryBytes) = fetchLoopback(route, entryUrl, null, 32768)
        val entryText = entryBytes.toString(Charsets.UTF_8)
        if (!entryText.trimStart().startsWith("#EXTM3U")) throw Outcome("PARSE")
        val entryLines = entryText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        var mediaUrl = entryUrl
        var mediaLines = entryLines
        if (entryLines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
            val variantRef = entryLines.firstOrNull { !it.startsWith("#") } ?: throw Outcome("EMPTY")
            mediaUrl = URI(entryUrl).resolve(variantRef).toString()
            val (_, variantBytes) = fetchLoopback(route, mediaUrl, null, 32768)
            val variantText = variantBytes.toString(Charsets.UTF_8)
            if (!variantText.trimStart().startsWith("#EXTM3U")) throw Outcome("PARSE")
            mediaLines = variantText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }
        val firstSegment = mediaLines.firstOrNull { !it.startsWith("#") }
            ?: mediaLines.firstNotNullOfOrNull { line ->
                Regex("""#EXT-X-MAP:.*URI="([^"]+)"""").find(line)?.groupValues?.get(1)
            }
            ?: throw Outcome("EMPTY")
        val segUrl = URI(mediaUrl).resolve(firstSegment).toString()
        val (_, segBytes) = fetchLoopback(route, segUrl, "bytes=0-65535", 65536)
        requireData(segBytes.isNotEmpty())
        route.checkStream()
    }

    private fun reverse() {
        // Fresh geometric fixture only, no camera, gallery or local file input.
        val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        for (y in 0..255) for (x in 0..255) bitmap.setPixel(x, y, android.graphics.Color.rgb(x, y, x xor y))
        val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        step("reverse", retryOnTransient = false) { r ->
            fun inspect(q: ReverseQuery) {
                val first = JSONArray(q.preview()).length()
                val total = if (q.hasMore()) JSONArray(q.all(r)).length() else first
                if (total == 0) throw Outcome("NO_MATCH")
            }
            val fixture = SearchPicture(bitmap, png.toByteArray())
            service.reverseImage(key, fixture.png, r).use { q ->
                if (q.browserUrl() == null) inspect(q)
                else {
                    trace.add(AndroidSources.Event.WEBVIEW)
                    browserResult(q, fixture, r).use(::inspect)
                }
            }
        }
        bitmap.recycle()
    }

    private fun findDynamicFilter(manifest: JSONObject): Triple<String, String, String>? {
        for (feedObj in manifest.optJSONArray("feeds").rows()) {
            val feedKey = feedObj.text("key")
            for (opt in feedObj.optJSONArray("options").rows()) {
                val deps = opt.optJSONArray("dependsOn")?.length() ?: 0
                if (opt.optBoolean("dynamic") && deps == 0 && opt.text("key").isNotEmpty()) {
                    return Triple("feed", feedKey, opt.text("key"))
                }
            }
        }
        for (opt in manifest.optJSONArray("searchFilters").rows()) {
            val deps = opt.optJSONArray("dependsOn")?.length() ?: 0
            if (opt.optBoolean("dynamic") && deps == 0 && opt.text("key").isNotEmpty()) {
                return Triple("search", "", opt.text("key"))
            }
        }
        return null
    }

    private fun fetchDetailFor(r: Request, metadata: Boolean, hasDetail: Boolean, row: JSONObject, board: Boolean): Pair<String, JSONObject> {
        val id = if (board) row.text("workId").ifEmpty { row.text("id") } else row.text("id")
        requireData(id.isNotEmpty())
        val raw = if (metadata || !hasDetail) browse(r, BrowseMethod.METADATA_DETAIL, id, row)
            else browse(r, BrowseMethod.DETAIL, id, row)
        val parsed = JSONObject(raw).also {
            requireData(it.text("title").isNotEmpty() || it.text("name").isNotEmpty())
            if (it.text("id").isNotEmpty() && it.text("id") != id) throw Outcome("MISMATCH")
        }
        return id to parsed
    }

    private fun probeMediaFor(
        r: Request,
        id: String,
        detailObj: JSONObject,
        hasVoiceDirectory: Boolean,
        article: Boolean,
    ) {
        val blocks = detailObj.optJSONArray("blocks").rows()
        val videoBlock = blocks.firstOrNull { it.text("type") == "video" }
        if (article && videoBlock == null) throw Outcome("UNSUPPORTED")
        val chapter = detailObj.optJSONArray("chapters").rows().firstOrNull()?.text("id")
            ?: detailObj.text("singleChapterId").ifEmpty { "_" }
        val root = detailObj.optJSONObject("voiceRoot")
        var episode = videoBlock?.text("id") ?: chapter
        if (hasVoiceDirectory && root != null) {
            var node: JSONObject = root
            repeat(5) {
                if (node.text("type") == "directory") {
                    val entries = JSONObject(browse(r, BrowseMethod.VOICE_DIRECTORY, id,
                        node.text("id"), JSONObject().put("page", 1))).getJSONArray("items").rows()
                    node = entries.firstOrNull { it.text("type") in setOf("audio", "video") }
                        ?: entries.firstOrNull { it.text("type") == "directory" } ?: throw Outcome("EMPTY")
                }
            }
            episode = node.text("id")
        }
        service.videoLines(key, id, episode, r).use { lines ->
            val webTarget = lines.webPlayback()
            if (webTarget != null) {
                requireData(webTarget.url().isNotEmpty())
                verifyWebVideo(webTarget)
                return
            }
            val options = lines.options()
            requireData(options.isNotEmpty())
            val preferredIdx = options.indexOfFirst { it.preferred }.takeIf { it >= 0 } ?: 0
            lines.play(preferredIdx, r).use { route ->
                try {
                    verifyPlayback(route)
                } finally {
                    route.revoke()
                }
            }
        }
    }

    fun run() {
        val m = step("manifest", retryOnTransient = false) { r ->
            if (wasDisabled) service.setPluginEnabled(key, true, r)
            JSONObject(service.sourceManifest(key, r)).also { requireData(it.text("key") == key) }
        } ?: return
        val caps = m.getJSONObject("capabilities")
        fun has(name: String) = caps.optBoolean(name)
        if (has("reverseSearch")) reverse()
        if (m.optBoolean("reverseSearchOnly")) return
        val ranking = m.optJSONArray("rankings").rows().firstOrNull()?.text("key")
        val feed = m.text("anonymousDefaultFeed").ifEmpty { m.text("defaultFeed") }
            .ifEmpty { m.optJSONArray("feeds").rows().firstOrNull()?.text("key").orEmpty() }
        val metadata = m.optBoolean("metadataOnly")
        val board = m.optBoolean("rankingOnly") || (feed.isEmpty() && ranking != null)
        if (!board && feed.isEmpty() && !has("search") && !has("metadataSearch") && has("subscription")) {
            if (m.optJSONObject("subscription")?.optBoolean("joinedTargets") == true) {
                step("targets") { r ->
                    val targets = JSONObject(browse(r, BrowseMethod.SUBSCRIPTION_TARGETS,
                        JSONObject().put("mode", "page"))).getJSONArray("targets")
                    if (targets.length() == 0) throw Outcome("NO_TARGET")
                }
            } else step("resolve") { r ->
                val target = JSONObject(browse(r, BrowseMethod.SUBSCRIPTION_RESOLVE, "demo"))
                requireData(target.text("id").isNotEmpty())
                throw Outcome("DEMO_ONLY")
            }
            return
        }
        val options = JSONObject().put("page", 1).put("options", JSONObject()).put("common", JSONObject())
        fun list(r: Request, opts: JSONObject): JSONObject {
            val raw = when {
                board -> browse(r, BrowseMethod.RANKING, ranking ?: feed, opts)
                feed.isNotEmpty() -> browse(r, BrowseMethod.FEED, feed, opts)
                has("search") -> {
                    val searchOpts = JSONObject(opts.toString())
                        .put("keyword", "test")
                        .put("filters", JSONObject())
                    browse(r, BrowseMethod.SEARCH, searchOpts)
                }
                has("metadataSearch") -> return JSONObject().put("items",
                    JSONArray(browse(r, BrowseMethod.METADATA_SEARCH, "test")))
                else -> throw Outcome("UNSUPPORTED")
            }
            return JSONObject(raw)
        }
        val first = step(if (board) "ranking" else if (feed.isEmpty()) "search" else "feed") { r ->
            list(r, options).also { page ->
                requireData(page.items().any { it.text("title").isNotEmpty() || it.text("name").isNotEmpty() })
            }
        } ?: return
        val items = first.items()

        // Verify ranking board on sites that declare rankings alongside regular feeds.
        if (!board && ranking != null) step("ranking") { r ->
            val rankOpts = JSONObject().put("page", 1).put("offset", 0)
                .put("options", JSONObject()).put("common", JSONObject())
            val rankPage = JSONObject(browse(r, BrowseMethod.RANKING, ranking, rankOpts))
            requireData(rankPage.items().any { it.text("title").isNotEmpty() || it.text("name").isNotEmpty() })
        }

        // Verify dynamic filterOptions when declared without unmet dependencies.
        val dynamicFilter = if (has("filterOptions")) findDynamicFilter(m) else null
        if (dynamicFilter != null) step("filters") { r ->
            val (scope, feedKey, filterKey) = dynamicFilter
            val req = JSONObject().put("scope", scope).put("filter", filterKey).put("values", JSONObject())
            if (scope == "feed") req.put("feed", feedKey) else req.put("keyword", "")
            requireData(JSONArray(browse(r, BrowseMethod.FILTER_OPTIONS, req)).length() > 0)
        }

        if (first.optBoolean("hasNext")) step("page2") { r ->
            val next = list(r, JSONObject(options.toString()).put("page", 2)
                .put("offset", items.size).put("cursor", first.opt("cursor"))).items()
            requireData(next.isNotEmpty())
            fun ids(rows: List<JSONObject>) = rows.map { it.text("id").ifBlank { it.text("title") } }
            if (ids(items) == ids(next)) throw Outcome("REPEATED")
        }

        val candidates = items.filter { it.text("id").isNotEmpty() }.take(3).ifEmpty { items.take(1) }
        var activeRow = candidates.first()
        var activeId = if (board) activeRow.text("workId").ifEmpty { activeRow.text("id") } else activeRow.text("id")

        // Run detail with up to 3 candidate samples if the first item happens to be login/VIP-restricted.
        val detail = if (!has("detail") && !has("metadataDetail")) null else step("detail") { r ->
            var lastFailure: Exception? = null
            var resolved: JSONObject? = null
            for (candidate in candidates) {
                try {
                    val (cid, parsed) = fetchDetailFor(r, metadata, has("detail"), candidate, board)
                    activeRow = candidate
                    activeId = cid
                    resolved = parsed
                    break
                } catch (e: SourceFailure.LoginRequired) {
                    lastFailure = e
                } catch (e: SourceFailure.Unsupported) {
                    lastFailure = e
                }
            }
            resolved ?: throw (lastFailure ?: Outcome("EMPTY"))
        }

        // Run search after detail so structured codes/tags/authors are available for site-accurate keywords.
        if (!result.has("search") && (has("search") || has("metadataSearch"))) step("search") { r ->
            val keywords = buildSearchKeywords(items, activeRow, detail, key).take(3)
            var matched = false
            for (kw in keywords) {
                val found = if (has("search")) {
                    val query = JSONObject().put("page", 1).put("keyword", kw).put("filters", JSONObject())
                        .put("options", JSONObject()).put("common", JSONObject())
                    JSONObject(browse(r, BrowseMethod.SEARCH, query)).items().isNotEmpty()
                } else {
                    JSONArray(browse(r, BrowseMethod.METADATA_SEARCH, kw)).length() > 0
                }
                if (found) {
                    matched = true
                    break
                }
            }
            requireData(matched)
        }

        val cover = activeRow.text("cover").ifEmpty { detail?.text("cover").orEmpty() }
        if (cover.isNotEmpty()) step("cover") { r ->
            service.sourceImages(key, store, r).use { decode(it.load(cover, r)) }
        }
        if (detail == null) return

        if (has("comments")) step("comments") { r ->
            var lastFailure: Exception? = null
            var ok = false
            val ordered = buildList {
                add(activeId to detail.optString("url"))
                for (cand in candidates) {
                    val cid = if (board) cand.text("workId").ifEmpty { cand.text("id") } else cand.text("id")
                    if (cid.isNotEmpty() && cid != activeId) add(cid to cand.optString("url"))
                }
            }
            for ((cid, workUrl) in ordered) {
                try {
                    val req = JSONObject()
                        .put("page", 1)
                        .put("cursor", JSONObject.NULL)
                        .put("sort", "default")
                        .put("parentId", JSONObject.NULL)
                        .put("context", JSONObject().put("url", workUrl))
                    val raw = JSONObject(browse(r, BrowseMethod.COMMENTS, cid, req))
                    requireData(raw.optJSONArray("items") != null)
                    ok = true
                    break
                } catch (e: SourceFailure.Unavailable) {
                    lastFailure = e
                }
            }
            if (!ok) throw (lastFailure ?: Outcome("EMPTY"))
        }

        if (has("metadataMagnets")) step("magnets") { r ->
            if (validMagnetCount(browse(r, BrowseMethod.METADATA_MAGNETS, activeId)) == 0) throw Outcome("NO_MATCH")
        }
        if (metadata) return

        val article = m.text("type") == "article"
        val blocks = detail.optJSONArray("blocks").rows()
        if (article) step("article") {
            requireData(blocks.any { it.text("type") in setOf("text", "image", "video") })
        }
        val chapter = detail.optJSONArray("chapters").rows().firstOrNull()?.text("id")
            ?: detail.text("singleChapterId").ifEmpty { "_" }
        val ref = ChapterKey(key, activeId, chapter)
        if (has("chapter") && m.text("type") == "comic") step("comic") { r ->
            service.comicChapter(store, ref, r).use {
                requireData(it.count() > 0)
                decode(it.image(0, false, false, r))
            }
        }
        if (has("textChapter")) step("novel") { r ->
            requireData(service.novelChapter(store, ref, "", "", r).text.isNotBlank())
        }
        if (has("gameResources")) step("offers") { r ->
            service.gameOffers(key, activeId, r).use { requireData(JSONArray(it.entries()).length() > 0) }
        }
        if (has("onlineGame")) step("game") { r ->
            service.onlineGame(key, activeId, r).use {
                val url = it.url()
                requireData(url.startsWith("https://"))
            }
        }
        if (has("tavernAsset")) step("card") { r ->
            service.tavernResource(store, key, activeId, activeRow.toString(), r).use { requireData(it.content().isNotBlank()) }
        }

        val videoBlock = blocks.firstOrNull { it.text("type") == "video" }
        if (article && videoBlock == null) return
        if (has("videos") || has("webVideo")) step("media", timeoutSec = 90L) { r ->
            var lastFailure: Exception? = null
            var succeeded = false
            val ordered = buildList {
                add(activeRow to detail)
                for (cand in candidates) {
                    val cid = if (board) cand.text("workId").ifEmpty { cand.text("id") } else cand.text("id")
                    if (cid.isNotEmpty() && cid != activeId) add(cand to null)
                }
            }
            for ((candRow, cachedDetail) in ordered) {
                try {
                    val (cid, det) = if (cachedDetail != null) activeId to cachedDetail
                        else fetchDetailFor(r, metadata, has("detail"), candRow, board)
                    probeMediaFor(r, cid, det, has("voiceDirectory"), article)
                    succeeded = true
                    break
                } catch (e: SourceFailure.Unsupported) {
                    lastFailure = e
                } catch (e: SourceFailure.LoginRequired) {
                    lastFailure = e
                } catch (e: Outcome) {
                    if (e.code == "UNSUPPORTED" && article) {
                        lastFailure = e
                    } else {
                        throw e
                    }
                }
            }
            if (!succeeded) throw (lastFailure ?: Outcome("EMPTY"))
        }
    }
}
