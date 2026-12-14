package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.park_ffi.*

@Composable
internal fun InvalidDownloadActions(store: ProgressStore, work: LibraryWork, prefs: ReaderPreferences, changed: () -> Unit) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun recover(remove: Boolean) {
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (remove) store.removeInvalidDownload(work.source, work.workId)
                    else store.downloadChapters(work.source, work.workId)
                }
            } catch (_: StorageException) {
                error = if (remove) "删除失败，请重试" else "下载记录恢复失败，请前往下载页处理"
            } finally { busy = false; changed() }
        }
    }
    Column(Modifier.padding(16.dp)) {
        Text(prefs.tr("下载记录恢复失败"), style = MaterialTheme.typography.titleMedium)
        Text(work.source)
        Text(prefs.tr("原始记录和本地文件已保留，可以重试或仅移除记录。"))
        error?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
        Row {
            TextButton(onClick = { recover(false) }, enabled = !busy) { Text(prefs.tr("重试")) }
            TextButton(onClick = { confirm = true }, enabled = !busy) { Text(prefs.tr("移除记录")) }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(prefs.tr("移除损坏的下载记录？")) },
        text = { Text(prefs.tr("只移除无法恢复的下载记录，保留本地文件。")) },
        confirmButton = { TextButton(onClick = { confirm = false; recover(true) }) { Text(prefs.tr("移除记录")) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(prefs.tr("取消")) } })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadChapterPicker(store: ProgressStore, work: LibraryWork, prefs: ReaderPreferences,
                                  dismiss: () -> Unit, changed: () -> Unit, open: (String) -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var chapters by remember(work.source, work.workId) { mutableStateOf<List<OfflineChapter>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var selection by rememberSaveable(work.source, work.workId) { mutableStateOf(arrayListOf<String>()) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val completed = remember(work.chapters) { work.chapters.mapTo(mutableSetOf()) { it.id } }
    val stream = work.media == "comic" && work.source != "local" && work.downloadStatus != 3
    val pending = work.pendingDeletion
    fun readable(id: String) = (id in completed || stream) && (pending == null || pending.isNotEmpty() && id !in pending)
    val onOpen by rememberUpdatedState(open)
    LaunchedEffect(work.source, work.workId, attempt) {
        failure = null
        try {
            val rows = withContext(Dispatchers.IO) { store.downloadChapters(work.source, work.workId) }
            val only = rows.singleOrNull()
            if (only != null && readable(only.id)) onOpen(only.id) else chapters = rows
        } catch (_: StorageException) { failure = "下载记录恢复失败" }
    }
    if (chapters == null && failure == null) return
    ModalBottomSheet(onDismissRequest = { if (!deleting) dismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).navigationBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ParkBarTitle(prefs.tr(if (work.media == "video") "下载的分集" else "下载的章节"))
                ParkTool(prefs.tr("删除 {value0}", mapOf("value0" to selection.size.toString())), R.drawable.delete_action,
                    enabled = selection.isNotEmpty() && !deleting && pending == null) {
                    confirm = true
                }
            }
            HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
            failure?.let { message ->
                Text(prefs.tr(message), color = MaterialTheme.colorScheme.error)
                if (chapters == null) TextButton(onClick = { attempt++ }) { Text(prefs.tr("重试")) }
            }
            if (deleting) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (chapters?.isEmpty() == true) Text(prefs.tr("未完成"))
            LazyColumn {
                items(chapters.orEmpty()) { ch ->
                    val checked = ch.id in selection
                    val canSelect = !deleting && pending == null
                    ListItem(headlineContent = { Text(ch.title) },
                        supportingContent = { Text(prefs.tr(if (ch.id in completed) "已下载" else "未完成")) },
                        leadingContent = { IconButton(enabled = !deleting && readable(ch.id), onClick = { open(ch.id) }) {
                            Icon(androidx.compose.ui.res.painterResource(R.drawable.play_action), prefs.tr(if (work.media == "video") "播放" else "阅读"))
                        } },
                        trailingContent = { Checkbox(checked = checked, onCheckedChange = null, enabled = canSelect) },
                        modifier = Modifier.clickable(enabled = canSelect, role = androidx.compose.ui.semantics.Role.Checkbox) {
                            selection = ArrayList(if (checked) selection - ch.id else selection + ch.id)
                        })
                }
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text(prefs.tr("删除下载？")) },
        text = { Text(prefs.tr("已下载的文件也会一并删除。")) },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(prefs.tr("取消")) } },
        confirmButton = { TextButton(onClick = {
            confirm = false; deleting = true; failure = null
            scope.launch {
                try { withContext(Dispatchers.IO) { store.deleteDownload(work.source, work.workId, selection.toList()) }; changed() }
                catch (_: StorageException) { failure = "删除失败，请重试" }
                finally { deleting = false }
            }
        }) { Text(prefs.tr("删除")) } })
}

@Composable
internal fun DownloadActions(store: ProgressStore, work: LibraryWork, prefs: ReaderPreferences, changed: (Boolean) -> Unit) {
    var choosing by remember(work.workId) { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<List<String>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun remove(ids: List<String>) {
        busy = true
        failed = false
        scope.launch {
            try {
                changed(withContext(Dispatchers.IO) { store.deleteDownload(work.source, work.workId, ids) })
            } catch (_: StorageException) {
                failed = true
                changed(false)
            } finally { busy = false }
        }
    }
    if (work.invalidDownload) return
    if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); return }
    val pending = work.pendingDeletion
    if (pending == null && work.downloadStatus in listOf(0,1,2,4)) {
        val running = work.downloadStatus in listOf(0,1)
        Row(Modifier.padding(horizontal = 16.dp),verticalAlignment = Alignment.CenterVertically) {
            Text(prefs.tr(when(work.downloadStatus) { 1 -> "正在下载"; 2 -> "已暂停"; 4 -> "下载失败"; else -> "等待下载" }), Modifier.weight(1f))
            ParkTool(prefs.tr(if (running) "暂停" else "继续"), if (running) R.drawable.pause_action else R.drawable.play_action) {
                busy = true
                scope.launch {
                    try { withContext(Dispatchers.IO) { store.setDownloadQueued(work.source,work.workId,!running) }; changed(false) }
                    catch (_: StorageException) { changed(false) }
                    finally { busy = false }
                }
            }
        }
    }
    if (pending != null || failed) {
        Row(Modifier.padding(horizontal = 16.dp),verticalAlignment = Alignment.CenterVertically) {
            Text(prefs.tr("删除失败，请重试"), Modifier.weight(1f), color=MaterialTheme.colorScheme.error)
            TextButton(onClick = { if (pending != null) remove(pending) else choosing = true }) { Text(prefs.tr("重试")) }
        }
    } else {
        Box(Modifier.padding(horizontal=16.dp)) {
            ParkTool(prefs.tr("删除"), R.drawable.delete_action) {
                if (work.chapters.size > 1) choosing = true else confirming = emptyList()
            }
        }
    }
    if (choosing) AlertDialog(onDismissRequest = { choosing = false }, title = { Text(prefs.tr("删除下载？")) },
        text = { LazyColumn {
            item { ListItem(headlineContent = { Text(prefs.tr("全部")) }, modifier = Modifier.clickable { choosing = false; confirming = emptyList() }) }
            items(work.chapters) { chapter -> ListItem(headlineContent = { Text(chapter.title) },
                modifier = Modifier.clickable { choosing = false; confirming = listOf(chapter.id) }) }
        } }, confirmButton = {}, dismissButton = { TextButton(onClick = { choosing = false }) { Text(prefs.tr("取消")) } })
    confirming?.let { ids ->
        AlertDialog(onDismissRequest = { confirming = null }, title = { Text(prefs.tr("删除下载？")) },
            text = { Text(if (ids.isEmpty()) work.title else work.chapters.first { it.id == ids.first() }.title) },
            confirmButton = { TextButton(onClick = { confirming = null; remove(ids) }) { Text(prefs.tr("删除")) } },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text(prefs.tr("取消")) } })
    }
}
