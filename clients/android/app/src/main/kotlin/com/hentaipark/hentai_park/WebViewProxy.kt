package com.hentaipark.hentai_park

import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal fun proxyAddress(value: String): URI? {
    val raw = value.trim()
    if (raw.isEmpty()) return null
    val uri = runCatching { URI(if ("://" in raw) raw else "http://$raw") }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null ||
        uri.port !in 1..65535 && uri.port != -1 || uri.rawAuthority.endsWith(':') ||
        !uri.rawPath.isNullOrEmpty() && uri.rawPath != "/" ||
        uri.rawQuery != null || uri.rawFragment != null) return null
    uri.rawUserInfo?.let { auth ->
        val user = auth.substringBefore(':')
        if (user.isEmpty() || user.contains("%3a", ignoreCase = true) ||
            uri.userInfo.any { it.isISOControl() || it == '\uFFFD' }) return null
    }
    return uri
}

internal val URI.proxyPort: Int
    get() = if (port != -1) port else if (scheme.equals("https", ignoreCase = true)) 443 else 80

internal object WebViewProxy {
    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor()
    private var activeProxy: String? = ""

    fun apply(proxy: String): Boolean {
        val normalized = proxy.trim()
        synchronized(lock) {
            if (activeProxy == normalized) return true
            if (Looper.myLooper() == Looper.getMainLooper() ||
                !WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return false
            val done = CompletableFuture<Void>()
            val controller = ProxyController.getInstance()
            try {
                if (normalized.isEmpty()) {
                    controller.clearProxyOverride(executor) { done.complete(null) }
                } else {
                    val uri = proxyAddress(normalized) ?: return false
                    val config = ProxyConfig.Builder()
                        .addProxyRule("${uri.scheme.lowercase()}://${uri.host}:${uri.proxyPort}")
                        .addBypassRule("localhost")
                        .addBypassRule("127.0.0.1")
                        .addBypassRule("[::1]")
                        .build()
                    controller.setProxyOverride(config, executor) { done.complete(null) }
                }
                done.get(2, TimeUnit.SECONDS)
                activeProxy = normalized
                return true
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                activeProxy = null
                return false
            }
        }
    }
}
