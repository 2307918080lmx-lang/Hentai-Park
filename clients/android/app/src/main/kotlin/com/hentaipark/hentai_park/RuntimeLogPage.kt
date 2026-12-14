@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private suspend fun diagnosticReport(context: Context, redacted: Boolean): String {
    val recent = RuntimeJournal.recent()
    val native = suspendCancellableCoroutine<List<Map<String, Any?>>> { continuation ->
        NativeCrashLog.read(context) { rows, error ->
            if (continuation.isActive) {
                if (error != null) continuation.resumeWithException(error) else continuation.resume(rows.orEmpty())
            }
        }
    }
    return buildString {
        appendLine(if (redacted) "Android" else "Android API ${Build.VERSION.SDK_INT}")
        for (line in recent) appendLine(line)
        for (record in native) {
            val fields = record["fields"] as? Map<*, *> ?: continue
            append(record["time"])
            for (key in listOf("event", "reason", "type", "exitStatus", "library")) {
                fields[key]?.let { append(" $key=$it") }
            }
            appendLine()
        }
    }.trimEnd()
}

@Composable
private fun JournalSwitch(title: String, detail: String?, value: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    ListItem(headlineContent = { Text(title) }, supportingContent = detail?.let { { Text(it) } },
        trailingContent = { Switch(value, null, enabled = enabled) },
        modifier = Modifier.toggleable(value, enabled = enabled, role = Role.Switch, onValueChange = change))
}

@Composable
internal fun RuntimeLogPage(prefs: ReaderPreferences, dismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var options by remember { mutableStateOf<RuntimeJournal.Options?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var choice by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block(); error = null }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "操作失败，请重试" }
            finally { busy = false }
        }
    }
    LaunchedEffect(revision, prefs.redactedLogs) {
        report = null
        try {
            options = RuntimeJournal.options()
            report = diagnosticReport(context, prefs.redactedLogs)
            error = null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "日志读取失败" }
    }
    BackHandler(onBack = dismiss)
    SettingsScrollPage(prefs, prefs.tr("运行日志"), dismiss) {
        FlowRow {
            ParkTool(prefs.tr("刷新"), R.drawable.refresh_action, enabled = !busy) { revision++ }
            val displayed = report
            ParkTool(prefs.tr("导出诊断日志"), R.drawable.settings_backup, enabled = !busy && displayed != null) {
                if (displayed != null) action {
                    val uri = withContext(Dispatchers.IO) { ExportFileProvider.shareDiagnostic(context, displayed) }
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newUri(context.contentResolver, "hentaipark_log.txt", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(intent, prefs.tr("导出诊断日志")))
                }
            }
        }
        options?.let { value ->
            val description = when {
                value.active -> "已开启，仅本次运行有效"
                value.scheduled -> "将在下次启动时开启"
                else -> "记录请求耗时、重试、缓存与播放器状态，不记录私人内容"
            }
            JournalSwitch(prefs.tr("debug 日志"), prefs.tr(description), value.active || value.scheduled, !busy) { enabled ->
                if (enabled) choice = true else action { RuntimeJournal.setDebug(false, false); revision++ }
            }
            JournalSwitch(prefs.tr("长效日志"), prefs.tr("追加保存运行日志，达到 100 MiB 后淘汰最早记录；关闭后立即覆盖历史，仅保留本次运行的最近日志。"),
                value.persistent, !busy) { enabled -> action { RuntimeJournal.retain(enabled); revision++ } }
        }
        JournalSwitch(prefs.tr("脱敏模式"), null, prefs.redactedLogs, !busy) { value -> action { prefs.setRedactedLogs(value) } }
        error?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
        report?.let { SelectionContainer { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) } }
    }
    if (choice) ModalBottomSheet(onDismissRequest = { choice = false }) {
        Text(prefs.tr("开启 debug 日志"), modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
        listOf(false to "仅本次开启", true to "仅下次开启").forEach { (next, label) ->
            TextButton(onClick = { choice = false; action { RuntimeJournal.setDebug(!next, next); revision++ } },
                modifier = Modifier.fillMaxWidth()) { Text(prefs.tr(label)) }
        }
    }
}
