package com.hentaipark.hentai_park

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.OfflineChapter

private fun Uri.directoryName() = DocumentsContract.getTreeDocumentId(this)
    .substringAfterLast('/').substringAfterLast(':').ifBlank { authority.orEmpty() }

@Composable
internal fun FolderLibrary(prefs: ReaderPreferences, back: () -> Unit) {
    val context = LocalContext.current
    val index = remember { FolderBooks.get(context) }
    val scope = rememberCoroutineScope()
    var roots by remember { mutableStateOf(emptyList<Uri>()) }
    var root by rememberSaveable { mutableStateOf<Uri?>(null) }
    var rows by remember { mutableStateOf(emptyList<FolderBook>()) }
    var limit by rememberSaveable { mutableIntStateOf(64) }
    var progress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var chapter by remember { mutableStateOf<FolderChapter?>(null) }
    val scroll = rememberLazyListState()

    fun editRoot(uri: Uri, remove: Boolean) {
        busy = true
        scope.launch {
            try {
                roots = withContext(Dispatchers.IO) {
                    if (remove) index.remove(uri) else index.add(uri)
                    index.trees()
                }
                rows = emptyList()
                root = if (remove) roots.firstOrNull() else uri
                limit = 64
                scanning = !remove
                error = null
                if (remove) rows = root?.let { withContext(Dispatchers.IO) { index.books(it, limit + 1) } }.orEmpty()
                scroll.scrollToItem(0)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "请重新选择文件夹以授予读取权限"
            } finally {
                busy = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) editRoot(it, false)
    }
    LaunchedEffect(root, limit, scanning) {
        busy = true
        try {
            roots = withContext(Dispatchers.IO) { index.trees() }
            if (root !in roots) root = roots.firstOrNull()
            val active = root ?: return@LaunchedEffect
            if (scanning) {
                error = null
                progress = 0 to 0
                withContext(Dispatchers.IO) {
                    index.scan(active) { completed, total ->
                        withContext(Dispatchers.Main) { progress = completed to total }
                    }
                }
            }
            rows = withContext(Dispatchers.IO) { index.books(active, limit + 1) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            error = "请重新选择文件夹以授予读取权限"
        } catch (_: Exception) {
            error = "加载失败"
        } finally {
            progress = null
            busy = false
        }
        scanning = false
    }
    LaunchedEffect(selected, rows) {
        val book = rows.firstOrNull { it.id == selected } ?: return@LaunchedEffect
        try {
            chapter = withContext(Dispatchers.IO) { index.open(book) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            error = "请重新选择文件夹以授予读取权限"
            selected = null
        } catch (_: Exception) {
            error = "文件缺失"
            selected = null
        }
    }
    fun close() {
        if (selected != null) {
            selected = null
            chapter = null
        } else back()
    }
    BackHandler { close() }
    chapter?.let {
        FolderReader(it, prefs, ::close)
        return
    }
    val active = root
    val idle = !busy && !scanning && selected == null
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = ParkGap.iconEdge, end = ParkGap.page - 6.dp), verticalAlignment = Alignment.CenterVertically) {
            ParkBackButton(prefs, onClick=::close)
            ParkBarTitle(prefs.tr("只读文件夹"))
            if (active != null) {
                IconButton(enabled = idle, onClick = { scanning = true }) {
                    Icon(painterResource(R.drawable.refresh_action), prefs.tr("刷新"))
                }
            }
            ParkTool(prefs.tr("添加文件夹"), R.drawable.add_action, enabled=idle) { picker.launch(null) }
        }
        if (active != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    TextButton(enabled = idle, onClick = { choosing = true }) {
                        Text(active.directoryName(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(painterResource(R.drawable.list_action), prefs.tr("只读文件夹"))
                    }
                    DropdownMenu(choosing, onDismissRequest = { choosing = false }) {
                        for (uri in roots) DropdownMenuItem(text = { Text(uri.directoryName()) }, onClick = {
                            choosing = false
                            if (uri != active) {
                                root = uri
                                rows = emptyList()
                                limit = 64
                                error = null
                                scope.launch { scroll.scrollToItem(0) }
                            }
                        })
                    }
                }
                TextButton(enabled = idle, onClick = { removing = true }) { Text(prefs.tr("移除")) }
            }
            if (removing) AlertDialog(
                onDismissRequest = { removing = false },
                title = { Text(active.directoryName()) },
                text = { Text(prefs.tr("移除文件夹引用和阅读进度？原文件会保留。")) },
                confirmButton = { TextButton(onClick = { removing = false; editRoot(active, true) }) { Text(prefs.tr("移除")) } },
                dismissButton = { TextButton(onClick = { removing = false }) { Text(prefs.tr("取消")) } },
            )
        }
        val scan = progress
        if (scan != null) Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (scan.second > 0) Text("${scan.first} / ${scan.second}", Modifier.weight(1f))
            else LinearProgressIndicator(Modifier.weight(1f))
            TextButton(onClick = { scanning = false }) { Text(prefs.tr("取消")) }
        } else if (!idle) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error != null) {
            Text(prefs.tr(error!!), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        } else if (idle && rows.isEmpty()) {
            Text(prefs.tr(if (root == null) "选择漫画所在的父文件夹，每个子文件夹为一本漫画。" else "暂无内容"),
                Modifier.padding(16.dp))
        }
        LazyColumn(Modifier.fillMaxSize(), state = scroll) {
            items(rows.take(limit), key = { it.id }) { book ->
                val info by produceState(FolderInfo(book.name), book) {
                    value = withContext(Dispatchers.IO) { readFolderInfo(context.contentResolver, book) }
                }
                ListItem(
                    headlineContent = { Text(info.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Column {
                            Text(buildList {
                                if (book.missing) add(prefs.tr("文件缺失"))
                                else {
                                    add(prefs.tr("{count} 页", mapOf("count" to book.count.toString())))
                                    if (info.expected?.let { it != book.count } == true) add(prefs.tr("不完整"))
                                }
                                if (info.author.isNotBlank()) add(info.author)
                                if (info.tags.isNotBlank()) add(info.tags)
                            }.joinToString(" · "), maxLines = 3, overflow = TextOverflow.Ellipsis)
                            info.web?.let { url ->
                                TextButton(onClick = {
                                    try { context.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                                    catch (_: Exception) { error = "加载失败" }
                                }) { Text(prefs.tr("在原站打开")) }
                            }
                        }
                    },
                    modifier = Modifier.clickable(enabled = idle && !book.missing) { error = null; selected = book.id },
                )
            }
            if (rows.size > limit) item {
                TextButton(onClick = { limit += 64 }, enabled = idle, modifier = Modifier.fillMaxWidth()) {
                    Text(prefs.tr("加载更多"))
                }
            }
        }
    }
}

@Composable
private fun FolderReader(folder: FolderChapter, prefs: ReaderPreferences, back: () -> Unit) {
    val chapter = remember(folder) { OfflineChapter("pages", "") }
    val work = remember(folder) {
        LibraryWork(
            downloaded = true, invalidDownload = false, pendingDeletion = null, downloadStatus = null,
            readerMode = folder.mode, media = "comic", source = "folder", workId = folder.book.id,
            title = folder.book.name, categoryNames = emptyList(), favorite = false, historyMs = null,
            historyChapter = null, historyPage = 0L, chapters = listOf(chapter), contentDomain = null, itemKind = null,
        )
    }
    ChapterReader(prefs.store, work, chapter, prefs, back, folder = folder) {}
}
