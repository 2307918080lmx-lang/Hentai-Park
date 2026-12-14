package com.hentaipark.hentai_park

import android.os.Handler
import android.os.SystemClock
import android.webkit.WebView
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

internal fun hasRequiredConfirmationCookies(view: WebView, url: String, conf: JSONObject): Boolean {
    val required = conf.optJSONArray("requiredCookies") ?: return false
    if (required.length() == 0) return false
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) return false
    val cookieManager = WebViewCompat.getProfile(view).cookieManager
    val present = CookieManagerCompat.getCookieInfo(cookieManager, url)
        .mapNotNull { line ->
            val pair = line.substringBefore(';')
            val name = pair.substringBefore('=').trim()
            val value = pair.substringAfter('=', "").trim()
            name.takeIf { it.isNotEmpty() && value.isNotEmpty() }
        }.toSet()
    return (0 until required.length()).all { idx ->
        val name = required.optString(idx)
        name.isNotEmpty() && name in present
    }
}

internal fun confirmationStateReady(view: WebView, url: String, conf: JSONObject): Boolean =
    (conf.optJSONArray("requiredCookies")?.length() ?: 0) == 0 || hasRequiredConfirmationCookies(view, url, conf)

internal fun runDeclarativeConfirmation(
    view: WebView,
    targetUrl: String,
    conf: JSONObject,
    handler: Handler,
    isCancelled: () -> Boolean,
    timeoutMs: Long = 15_000L,
    documentGeneration: () -> Long? = { 0L },
    clock: () -> Long = { SystemClock.elapsedRealtime() },
    onDone: (Boolean) -> Unit,
) {
    val deadline = clock() + timeoutMs
    var submittedGeneration: Long? = null
    var submissions = 0
    val maxSubmissions = 4
    var stableUrl: String? = null
    var stableSince = 0L

    val script = uniffi.park_ffi.documentConfirmationScript()
    val rule = JSONObject.quote(conf.toString())
    val address = JSONObject.quote(targetUrl)

    var finished = false
    val timeout = object : Runnable {
        override fun run() {
            if (!finished) {
                if (isCancelled() || clock() >= deadline) {
                    finished = true
                    onDone(false)
                } else {
                    val remaining = (deadline - clock()).coerceAtLeast(100L)
                    handler.postDelayed(this, remaining)
                }
            }
        }
    }
    fun finish(success: Boolean) {
        if (finished) return
        finished = true
        handler.removeCallbacks(timeout)
        onDone(success)
    }
    fun expired() = finished || isCancelled() || clock() >= deadline

    fun step() {
        if (expired()) return finish(false)
        val generation = documentGeneration()
        val url = view.url
        if (generation == null || url == null) {
            stableUrl = null
            handler.postDelayed(::step, 250)
            return
        }
        val alreadySubmitted = submittedGeneration == generation || submissions >= maxSubmissions
        view.evaluateJavascript("$script(JSON.parse($rule), $address, $alreadySubmitted)") { raw ->
            if (expired()) return@evaluateJavascript finish(false)
            val state = raw?.trim('"')
            // A navigation can start before the submit callback is delivered.
            // Never replay an action on the same document generation, while still
            // allowing a distinct next-stage document generation (up to maxSubmissions).
            val changed = generation != documentGeneration() || view.url != url
            if (state == "SUBMITTED") {
                submittedGeneration = generation
                submissions++
            } else if (state == null || state == "null" || changed) {
                submittedGeneration = generation
            }
            if (!changed && state?.startsWith("READY:") == true &&
                android.net.Uri.parse(url).scheme.equals("https", true) &&
                confirmationStateReady(view, url, conf)) {
                val marker = "$generation:$url:$state"
                if (stableUrl != marker) {
                    stableUrl = marker
                    stableSince = clock()
                }
                if (clock() - stableSince >= 500) {
                    finish(!expired())
                    return@evaluateJavascript
                }
            } else {
                stableUrl = null
            }
            // The next document can briefly have no gate and no ready content.
            handler.postDelayed(::step, if (state == "SUBMITTED") 350L else 250L)
        }
    }
    handler.postDelayed(timeout, timeoutMs)
    step()
}
