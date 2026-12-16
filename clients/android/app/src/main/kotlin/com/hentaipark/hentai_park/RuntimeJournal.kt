package com.hentaipark.hentai_park

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 诊断记录只接受固定事件，原生崩溃仍由 NativeCrashLog 独立负责。 */
internal object RuntimeJournal {
    enum class Event(val key: String, val outcome: String, val debug: Boolean = false) {
        Started("session", "started"),
        DebugOn("debug_mode", "started"),
        DebugOff("debug_mode", "complete"),
        Retain("log_retention", "started"),
        Discard("log_retention", "complete"),
        PlayerStart("player", "started", true),
        PlayerStop("player", "complete", true),
        MediaWarning("media_warning", "failed"),
        MediaError("media_error", "failed"),
        MediaDocumentReady("media_document", "complete", true),
        MediaDocumentFailure("media_document", "failed", true),
        SourceHost("source_host", "failure", true),
        SourceManifest("source_manifest", "failure", true),
        SourceImages("source_images", "failure", true),
        SourceFeed("source_feed", "failure", true),
        SourceSearch("source_search", "failure", true),
        SourceDetail("source_detail", "failure", true),
        SourceProbe("source_probe", "failure", true),
        Translation("translation", "failure", true)
    }

    // 只允许固定分类，日志写入和读回都不接收异常文本、URL 或搜索词。
    enum class Code { NETWORK, TIMEOUT, BLOCKED, PARSE, CONFIG, AUTH, UNSUPPORTED, CONFIRM_REQUIRED, UNKNOWN, LIMIT, NOT_FOUND }
    enum class Reason { CONNECTION, RECEIVE_TIMEOUT, FIREWALL_BLOCKED, DNS }

    fun sourceFailure(event: Event, error: Exception) {
        val code = when (error) {
            is uniffi.park_ffi.SourceFailure.FirewallBlocked, is uniffi.park_ffi.SourceFailure.AccessDenied -> Code.BLOCKED
            is kotlinx.coroutines.CancellationException, is uniffi.park_ffi.SourceFailure.Cancelled, is ManualReadDismissed -> return
            is uniffi.park_ffi.SourceFailure.Timeout, is uniffi.park_ffi.SourceFailure.ReceiveTimeout -> Code.TIMEOUT
            is uniffi.park_ffi.SourceFailure.Network, is uniffi.park_ffi.SourceFailure.Connection -> Code.NETWORK
            is uniffi.park_ffi.SourceFailure.Dns -> Code.NETWORK
            is uniffi.park_ffi.SourceFailure.Limit -> Code.LIMIT
            is uniffi.park_ffi.SourceFailure.Parse, is org.json.JSONException -> Code.PARSE
            is uniffi.park_ffi.SourceFailure.Configuration -> Code.CONFIG
            is uniffi.park_ffi.SourceFailure.LoginRequired -> Code.AUTH
            is uniffi.park_ffi.SourceFailure.ConfirmationRequired -> Code.CONFIRM_REQUIRED
            is uniffi.park_ffi.SourceFailure.Unsupported -> Code.UNSUPPORTED
            is uniffi.park_ffi.SourceFailure.NotFound -> Code.NOT_FOUND
            else -> Code.UNKNOWN
        }
        val reason = when (error) {
            is uniffi.park_ffi.SourceFailure.FirewallBlocked -> Reason.FIREWALL_BLOCKED
            is uniffi.park_ffi.SourceFailure.Connection -> Reason.CONNECTION
            is uniffi.park_ffi.SourceFailure.Dns -> Reason.DNS
            is uniffi.park_ffi.SourceFailure.ReceiveTimeout -> Reason.RECEIVE_TIMEOUT
            else -> null
        }
        record(event, code, reason)
    }

    data class Options(val persistent: Boolean, val scheduled: Boolean, val active: Boolean)
    private val worker = Executors.newSingleThreadExecutor()
    private val dispatcher = worker.asCoroutineDispatcher()
    private lateinit var root: File
    private val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private val isoTime = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,9})?Z")
    private var startupNotice = false
    private var initialized = false
    private var current = Options(false, false, false)
    private val preferences get() = AtomicFile(File(root, "log_preferences.json"))
    private fun log(index: Int) = File(root, if (index == 0) "logs/runtime.log" else "logs/runtime.log.$index")

    fun start(context: Context) {
        root = File(context.filesDir, "park")
        // 首次安装由书库先建立数据库，诊断写入须在书库就绪之后。
    }

    private fun initialize() {
        if (initialized) return
        val stored = try {
            preferences.openRead().bufferedReader().use { JSONObject(it.readText()) }
        } catch (_: java.io.FileNotFoundException) { JSONObject() }
        val next = stored.optBoolean("debugNextLaunch")
        val options = Options(stored.optBoolean("persistent"), false, next)
        if (next) persist(options)
        if (!options.persistent) clearHistory()
        current = options
        append(Event.Started)
        startupNotice = next
        initialized = true
    }

    private fun persist(options: Options) {
        check(root.isDirectory || root.mkdirs())
        val file = preferences
        val stream = file.startWrite()
        try {
            stream.write(JSONObject().put("persistent", options.persistent)
                .put("debugNextLaunch", options.scheduled).toString().toByteArray())
            file.finishWrite(stream)
        } catch (error: Throwable) { file.failWrite(stream); throw error }
    }

    suspend fun takeStartupNotice() = withContext(dispatcher) {
        initialize()
        startupNotice.also { startupNotice = false }
    }

    suspend fun options() = withContext(dispatcher) { initialize(); current }

    suspend fun setDebug(active: Boolean, next: Boolean) = withContext(dispatcher) {
        initialize()
        val updated = current.copy(active = active, scheduled = next)
        persist(updated)
        current = updated
        if (!next) append(if (active) Event.DebugOn else Event.DebugOff)
        current
    }

    suspend fun retain(enabled: Boolean) = withContext(dispatcher) {
        initialize()
        val updated = current.copy(persistent = enabled)
        persist(updated)
        current = updated
        if (!enabled) clearHistory()
        append(if (enabled) Event.Retain else Event.Discard)
        current
    }

    private fun clearHistory() {
        for (i in 0 until 20) {
            val file = log(i)
            check(!file.exists() || file.delete())
        }
    }

    fun record(event: Event, code: Code? = null, reason: Reason? = null) {
        worker.execute {
            if (File(root, "park.db").isFile) runCatching {
                initialize()
                if (!event.debug || current.active) append(event, code, reason = reason)
            }
        }
    }

    fun mediaDocument(success: Boolean, elapsedMs: Long, status: Int) {
        worker.execute {
            if (File(root, "park.db").isFile) runCatching {
                initialize()
                if (current.active) append(if (success) Event.MediaDocumentReady else Event.MediaDocumentFailure,
                    if (success) null else Code.TIMEOUT, elapsedMs.coerceIn(0, 60_000), status.takeIf { it in 100..599 })
            }
        }
    }

    private fun append(event: Event, code: Code? = null, elapsedMs: Long? = null, status: Int? = null, reason: Reason? = null) {
        val fields = JSONObject().put("event", event.key).put("outcome", event.outcome)
        if (event.debug) fields.put("level", "debug")
        if (code != null) fields.put("code", code.name)
        if (reason != null) fields.put("reason", reason.name)
        if (elapsedMs != null) fields.put("elapsedMs", elapsedMs)
        if (status != null) fields.put("status", status)
        val line = JSONObject().put("time", timestamp.format(Date())).put("fields", fields).toString() + "\n"
        val bytes = line.toByteArray()
        val file = log(0)
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        val count = if (current.persistent) 20 else 2
        val limit = (if (current.persistent) 5L else 1L) * 1024 * 1024
        if (file.length() + bytes.size > limit) {
            val last = log(count - 1)
            check(!last.exists() || last.delete())
            for (i in count - 2 downTo 0) {
                val prior = log(i)
                check(!prior.exists() || prior.renameTo(log(i + 1)))
            }
        }
        file.appendBytes(bytes)
    }

    suspend fun recent(): List<String> = withContext(dispatcher) {
        initialize()
        val result = ArrayDeque<String>()
        // 读回旧文件时同样只接受受支持的事件与固定字段。
        val accepted = Event.entries.map { it.key to it.outcome }.toSet()
        for (i in 19 downTo 0) {
            val file = log(i)
            if (!file.isFile) continue
            file.useLines { lines -> lines.forEach { line ->
                val item = runCatching { JSONObject(line) }.getOrNull()
                val fields = item?.optJSONObject("fields")
                if (fields != null) {
                    val event = fields.optString("event") to fields.optString("outcome")
                    val time = item.optString("time").takeIf(isoTime::matches)
                    if (time != null && event in accepted) {
                        if (result.size >= 2000) result.removeFirst()
                        val debug = if (fields.optString("level") == "debug") " level=debug" else ""
                        val code = Code.entries.firstOrNull { it.name == fields.optString("code") }?.let { " code=${it.name}" }.orEmpty()
                        val reason = Reason.entries.firstOrNull { it.name == fields.optString("reason") }?.let { " reason=${it.name}" }.orEmpty()
                        val elapsed = fields.optLong("elapsedMs", -1).takeIf { it in 0..60_000 }?.let { " elapsedMs=$it" }.orEmpty()
                        val status = fields.optInt("status", 0).takeIf { it in 100..599 }?.let { " status=$it" }.orEmpty()
                        result.addLast("$time event=${event.first} outcome=${event.second}$debug$code$reason$elapsed$status")
                    }
                }
            } }
        }
        result.toList()
    }
}
