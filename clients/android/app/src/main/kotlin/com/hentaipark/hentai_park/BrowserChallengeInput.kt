package com.hentaipark.hentai_park

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

private const val challengeScript = """

(() => {
  if (window !== window.top || window.__parkChallengeInput) return;
  const roots = new WeakMap();
  const attach = Element.prototype.attachShadow;
  Element.prototype.attachShadow = function(...args) {
    const root = Reflect.apply(attach, this, args);
    roots.set(this, root);
    return root;
  };
  const token = [...crypto.getRandomValues(new Uint32Array(4))].join('-');
  let attempts = 0, lastInput = -Infinity;
  const trusted = value => {
    try {
      const u = new URL(value);
      return u.protocol === 'https:' && u.hostname === 'challenges.cloudflare.com' &&
        !u.port && !u.username && !u.password;
    } catch (_) { return false; }
  };
  const snapshot = (expected, take = false) => {
    const attemptToken = token + '-' + attempts;
    if (attempts >= 3 || performance.now() - lastInput < 8000 ||
        (expected && expected !== attemptToken) || document.readyState !== 'complete') return null;
    const frames = [];
    let budget = 10000;
    const visit = (root, depth = 0) => {
      if (depth > 32) { budget = 0; return; }
      for (const el of root.querySelectorAll('*')) {
        if (--budget <= 0) return;
        if (el.tagName === 'IFRAME' && trusted(el.src)) frames.push(el);
        const shadow = roots.get(el) || el.shadowRoot;
        if (shadow) visit(shadow, depth + 1);
      }
    };
    visit(document);
    if (budget <= 0 || frames.length !== 1) return null;
    const frame = frames[0], r = frame.getBoundingClientRect();
    for (let node = frame; node; node = node.parentElement || node.getRootNode().host) {
      const style = getComputedStyle(node);
      if (style.visibility !== 'visible' || style.display === 'none' || Number(style.opacity) === 0) return null;
    }
    if (r.width < 290 || r.width > 310 || r.height < 60 || r.height > 85 ||
        r.x < 0 || r.y < 0 || r.right > innerWidth || r.bottom > innerHeight) return null;
    const x = r.x + 28, y = r.y + r.height / 2;
    let root = document, hit;
    for (let depth = 0; depth <= 32; depth++) {
      hit = root.elementFromPoint(x, y);
      if (!hit) return null;
      const shadow = roots.get(hit) || hit.shadowRoot;
      if (!shadow) break;
      root = shadow;
    }
    if (hit !== frame) return null;
    if (take) { attempts++; lastInput = performance.now(); }
    return {token: attemptToken, url: location.href, frame: frame.src, x, y,
      width: innerWidth, height: innerHeight};
  };
  Object.defineProperty(window, '__parkChallengeInput', {
    value: Object.freeze({snapshot}), configurable: false, writable: false
  });
})();

"""

internal fun installChallengeInput(view: WebView) {
    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
        WebViewCompat.addDocumentStartJavaScript(view, challengeScript, setOf("*"))
    }
}

private fun challengeDocumentAddress(value: String): String? = runCatching {
    val uri = Uri.parse(value)
    if (!uri.scheme.equals("https", true) || uri.host.isNullOrBlank() ||
        uri.userInfo != null || uri.port !in listOf(-1, 443)) null
    else {
        val query = uri.encodedQuery?.split('&')?.filterNot { part ->
            Uri.decode(part.substringBefore('=')).startsWith("__cf_chl_")
        }?.joinToString("&")?.takeIf { it.isNotEmpty() }
        uri.buildUpon().encodedQuery(query).build().toString()
    }
}.getOrNull()

internal fun observeChallengeInput(view: WebView, url: String, current: () -> Boolean) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    val documentAddress = challengeDocumentAddress(url) ?: return
    val handler = Handler(Looper.getMainLooper())
    // Ordinary browser pages are also handled by this shared transport. Keep
    // the initial probe short so every page does not spend 30 seconds doing
    // JavaScript evaluations. Once a challenge marker is found, allow enough
    // time for the checkbox iframe to initialize and complete.
    val probeDeadline = SystemClock.elapsedRealtime() + 5_000L
    val deadline = SystemClock.elapsedRealtime() + 30_000L
    fun sameDocument() = current() && runCatching {
        view.url?.let(::challengeDocumentAddress) == documentAddress
    }.getOrDefault(false)
    fun valid() = sameDocument() && view.isAttachedToWindow && view.isShown
    fun touch(start: Long, action: Int, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    fun attempt() {
        if (!sameDocument() || SystemClock.elapsedRealtime() >= deadline) return
        if (!valid()) { handler.postDelayed(::attempt, 1000); return }
        val currentUrl = view.url ?: return
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) { handler.postDelayed(::attempt, 1000); return }
        val started = SystemClock.uptimeMillis()
        view.evaluateJavascript("""(() => {
          const html = document.documentElement?.outerHTML || '';
          if (!/(?:window\.)?_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(html)
              && !/^(?:Just a moment|Attention Required)\b/i.test(document.title || '')) return false;
          return JSON.stringify(window.__parkChallengeInput?.snapshot(null, false) || null);
        })()""") { raw ->
            if (raw == "false" && SystemClock.elapsedRealtime() >= probeDeadline) return@evaluateJavascript
            val first = runCatching {
                val encoded = org.json.JSONTokener(raw).nextValue() as? String ?: return@runCatching null
                JSONObject(encoded)
            }.getOrNull()
            val token = first?.optString("token").orEmpty()
            if (token.isNotEmpty() && token.length <= 160 && valid() && view.url == currentUrl) {
                view.evaluateJavascript("JSON.stringify(window.__parkChallengeInput?.snapshot(${JSONObject.quote(token)}, true) || null)") { encoded ->
                    runCatching {
                        val value = org.json.JSONTokener(encoded).nextValue() as? String ?: return@runCatching
                        val data = JSONObject(value)
                        val frame = Uri.parse(data.getString("frame"))
                        val vw = data.getDouble("width")
                        val vh = data.getDouble("height")
                        val x = data.getDouble("x")
                        val y = data.getDouble("y")
                        val sx = width / vw
                        val sy = height / vh
                        if (!valid() || view.url != currentUrl || view.width != width || view.height != height ||
                            SystemClock.uptimeMillis() - started > 1500 ||
                            data.getString("token") != token || data.getString("url") != currentUrl ||
                            !frame.scheme.equals("https", true) || frame.host != "challenges.cloudflare.com" ||
                            frame.userInfo != null || frame.port !in listOf(-1, 443) ||
                            !listOf(vw, vh, x, y, sx, sy).all { it.isFinite() } ||
                            sx !in 0.1..10.0 || kotlin.math.abs(sy / sx - 1) > 0.02 ||
                            x <= 0 || x >= vw || y <= 0 || y >= vh) return@runCatching
                        val time = SystemClock.uptimeMillis()
                        val px = (x * sx).toFloat()
                        val py = (y * sx).toFloat()
                        var down = false
                        try {
                            down = touch(time, MotionEvent.ACTION_DOWN, px, py)
                            touch(time, MotionEvent.ACTION_UP, px, py)
                            down = false
                        } finally {
                            if (down) touch(time, MotionEvent.ACTION_CANCEL, px, py)
                        }
                    }
                }
            }
            if (sameDocument()) handler.postDelayed(::attempt, 1000)
        }
    }
    // Give the cross-origin frame time to initialize after the main page finishes.
    handler.postDelayed(::attempt, 1500)
}

/** Wait for the verification document to disappear before a one-shot operation. */
internal fun waitForChallengeDocument(view: WebView, url: String, current: () -> Boolean, onReady: () -> Unit) {
    val documentAddress = challengeDocumentAddress(url) ?: return
    val handler = Handler(Looper.getMainLooper())
    var stableKey: String? = null
    var stableSince = 0L
    fun poll() {
        if (!current()) return
        val address = runCatching { view.url }.getOrNull() ?: return
        if (challengeDocumentAddress(address) != documentAddress) return
        view.evaluateJavascript("""(() => {
          const html = document.documentElement?.outerHTML || '';
          const blocked = /(?:window\.)?_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']/i.test(html) ||
            /^(?:Just a moment|Attention Required)\b/i.test(document.title || '');
          if (document.readyState !== 'complete' || !html || blocked) return null;
          return JSON.stringify({url:location.href, document: document.documentElement.__parkReadyDocument ||= crypto.randomUUID()});
        })()""") { raw ->
            if (!current()) return@evaluateJavascript
            val state = runCatching {
                val encoded = org.json.JSONTokener(raw).nextValue() as? String ?: return@runCatching null
                JSONObject(encoded)
            }.getOrNull()
            val actual = runCatching { view.url }.getOrNull()
            val key = state?.optString("document")?.takeIf { it.isNotEmpty() }
            if (key != null && actual != null && actual == state.optString("url") && challengeDocumentAddress(actual) == documentAddress) {
                if (stableKey != key) { stableKey = key; stableSince = SystemClock.elapsedRealtime() }
                if (SystemClock.elapsedRealtime() - stableSince >= 500) { onReady(); return@evaluateJavascript }
            } else stableKey = null
            handler.postDelayed(::poll, 300)
        }
    }
    poll()
}

/** document.write does not necessarily produce another WebView onPageFinished callback. */
internal fun waitForWrittenDocument(view: WebView, token: String, current: () -> Boolean, onWritten: (String) -> Unit) {
    val handler = Handler(Looper.getMainLooper())
    fun poll() {
        if (!current()) return
        view.evaluateJavascript("document.documentElement?.getAttribute('data-park-reverse-upload') === ${JSONObject.quote(token)}") { raw ->
            if (!current()) return@evaluateJavascript
            if (raw == "true") {
                view.url?.let(onWritten)
            } else handler.postDelayed(::poll, 300)
        }
    }
    poll()
}
