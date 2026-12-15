package com.hentaipark.hentai_park

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.park_ffi.*
import java.io.File

private data class ExportResult(val files: List<File> = emptyList(), val failed: Boolean = false)
private data class ExportKey(val source: String, val work: String, val format: ComicFormat)
private object ExportJobs {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val tasks = mutableStateMapOf<ExportKey, ExportResult?>()
    val titles = mutableStateMapOf<ExportKey, String>()
    val queue = Mutex()

    fun start(context: Context, key: ExportKey, title: String, limit: Int, directory: File, locale: String) {
        if (tasks.containsKey(key) && tasks[key] == null) return
        tasks[key] = null
        titles[key] = title
        scope.launch {
            try {
                val names = withContext(Dispatchers.IO) {
                    queue.withLock {
                        openLibrary(context).use { store ->
                            Request().use { call ->
                                store.exportComic(key.source, key.work, key.format, limit, directory.path,
                                    context.cacheDir.path, locale, call)
                            }
                        }
                    }
                }
                tasks[key] = ExportResult(names.map { File(directory, it) })
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { tasks[key] = ExportResult(failed = true) }
        }
    }
}

private data class ExportedFile(val file:File,val size:Long,val modified:Long) {
    fun isCurrent() = file.absoluteFile==file.canonicalFile && file.isFile &&
        file.length()==size && file.lastModified()==modified
}

private fun exportedFiles(context:Context, configured:String):List<ExportedFile> {
    val roots = mutableSetOf(File(downloadDirectory(context,configured),"exports"))
    val history = File(context.filesDir,"park/export_directories.json")
    if (history.exists()) {
        val saved=org.json.JSONArray(history.readText())
        for (index in 0 until saved.length()) {
            val dir=File(saved.getString(index))
            require(dir.isAbsolute && dir.name=="exports")
            roots.add(dir)
        }
    }
    return roots.map { it.canonicalFile }.distinct().flatMap { dir ->
        if (!dir.exists()) emptyList() else requireNotNull(dir.listFiles()).mapNotNull { file ->
            if (!file.name.startsWith(".") && file.isFile && file==file.canonicalFile)
                ExportedFile(file,file.length(),file.lastModified()) else null
        }
    }.sortedByDescending { it.modified }
}

@Composable
internal fun ExportLibrary(prefs:ReaderPreferences, back:()->Unit) {
    BackHandler(onBack=back)
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<ExportedFile>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<ExportedFile?>(null) }
    val jobs=ExportJobs.tasks.toMap()
    val saver=rememberDocumentSaver { saved ->
        if(saved!=null) android.widget.Toast.makeText(context,
            prefs.tr(if(saved) "已保存" else "保存失败，请重试"),android.widget.Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(jobs,prefs.downloadDirectory,revision) {
        failed=false
        try { rows=withContext(Dispatchers.IO){exportedFiles(context,prefs.downloadDirectory)} }
        catch(e:CancellationException){throw e}
        catch(_:Exception){failed=true}
    }
    fun save(row:ExportedFile) {
        scope.launch {
            try {
                val uri=withContext(Dispatchers.IO) { check(row.isCurrent());ExportFileProvider.grant(context,row.file) }
                saver(uri,row.file.name,if(row.file.extension=="pdf") "application/pdf" else "application/vnd.comicbook+zip")
            } catch(e:CancellationException){throw e}
            catch(_:Exception){failed=true}
        }
    }
    fun share(row:ExportedFile) {
        try {
            check(row.isCurrent())
            val uri=ExportFileProvider.grant(context,row.file)
            val intent=Intent(Intent.ACTION_SEND).setType(context.contentResolver.getType(uri))
                .putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(intent,prefs.tr("分享")))
        } catch(_:Exception){failed=true}
    }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = ParkGap.iconEdge), verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            ParkBackButton(prefs, onClick = back)
            ParkBarTitle(prefs.tr("导出文件"))
        }
        if(failed) Failure("操作失败，请重试",prefs::tr){revision++}
        if (rows==null && !failed) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn {
            if(jobs.isNotEmpty()) item { Text(prefs.tr("导出任务"),Modifier.padding(16.dp)) }
            items(jobs.keys.toList()) { key ->
                val result=jobs[key]
                ListItem(headlineContent={Text(ExportJobs.titles[key].orEmpty()+" · "+key.format.name)},
                    supportingContent={Text(when {
                        result==null -> prefs.tr("正在导出…")
                        result.failed -> prefs.tr("导出失败，请重试")
                        else -> prefs.tr("已导出 {value0} 个文件",mapOf("value0" to result.files.size.toString()))
                    })},trailingContent={if(result!=null)TextButton(onClick={ExportJobs.tasks.remove(key);ExportJobs.titles.remove(key)}){Text(prefs.tr("移除记录"))}})
            }
            if (!rows.isNullOrEmpty()) item { Text(prefs.tr("已导出"),Modifier.padding(16.dp)) }
            items(rows.orEmpty(),key={it.file.path}) { row ->
                ListItem(headlineContent={Text(row.file.name)},supportingContent={Text(android.text.format.Formatter.formatShortFileSize(context,row.size))},
                    modifier=Modifier.clickable{share(row)},trailingContent={
                        Row {
                            TextButton(onClick={save(row)}){Text(prefs.tr("保存"))}
                            TextButton(onClick={share(row)}){Text(prefs.tr("分享"))}
                            TextButton(onClick={confirming=row}){Text(prefs.tr("删除"))}
                        }
                    })
            }
            if(!failed && rows?.isEmpty()==true && jobs.isEmpty()) item {
                ListItem(headlineContent={Text(prefs.tr("还没有导出文件"))},supportingContent={Text(prefs.tr("在下载项的更多菜单中导出 PDF 或 CBZ"))})
            }
        }
    }
    confirming?.let { row ->
        AlertDialog(onDismissRequest={confirming=null},title={Text(prefs.tr("删除导出文件？"))},text={Text(row.file.name)},
            dismissButton={TextButton(onClick={confirming=null}){Text(prefs.tr("取消"))}},
            confirmButton={TextButton(onClick={
                confirming=null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { check(row.isCurrent() && row.file.delete()) }
                        revision++
                    } catch(e:CancellationException){throw e}
                    catch(_:Exception){failed=true}
                }
            }){Text(prefs.tr("删除"))}})
    }
}

@Composable
internal fun ComicExports(work: LibraryWork, prefs: ReaderPreferences, menuDone: (() -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val directory = File(downloadDirectory(context,prefs.downloadDirectory),"exports")
    var choosePages by rememberSaveable { mutableStateOf(false) }
    val choices = listOf(100, 300, 1000, 0)
    var limit by rememberSaveable { mutableIntStateOf(prefs.pdfPages.takeIf { it in choices } ?: 300) }
    var editError by remember { mutableStateOf(false) }
    val jobs = ExportJobs.tasks.filterKeys { it.source==work.source && it.work==work.workId }
    val busy = jobs.containsValue(null)
    fun run(format: ComicFormat, pages: Int) {
        ExportJobs.start(context.applicationContext, ExportKey(work.source,work.workId,format), work.title, pages, directory, prefs.copy.locale())
        menuDone?.invoke()
    }
    if (menuDone != null) {
        ListItem(headlineContent={Text(prefs.tr("导出为 CBZ"))}, modifier=Modifier.clickable(enabled=jobs.none { it.key.format==ComicFormat.CBZ && it.value==null }) { run(ComicFormat.CBZ,0) })
        ListItem(headlineContent={Text(prefs.tr("导出为 PDF"))}, supportingContent={Text(prefs.tr("按已完成章节导出，动图仅保留第一帧"))}, modifier=Modifier.clickable(enabled=jobs.none { it.key.format==ComicFormat.PDF && it.value==null }) { choosePages=true })
    } else {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Row {
                TextButton(enabled = jobs.none { it.key.format==ComicFormat.CBZ && it.value==null },onClick = { run(ComicFormat.CBZ,0) }) { Text(prefs.tr("导出为 CBZ")) }
                TextButton(enabled = jobs.none { it.key.format==ComicFormat.PDF && it.value==null },onClick = { choosePages=true }) { Text(prefs.tr("导出为 PDF")) }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            for (result in jobs.values.filterNotNull()) {
                if (result.failed) Text(prefs.tr("导出失败，请重试"))
                for (file in result.files) TextButton(onClick = {
                    val uri = ExportFileProvider.grant(context,file)
                    val mime = if (file.extension == "pdf") "application/pdf" else "application/vnd.comicbook+zip"
                    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val share = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    try { context.startActivity(view) } catch (_: android.content.ActivityNotFoundException) {
                        context.startActivity(Intent.createChooser(share,prefs.tr("分享")))
                    }
                }) { Text(file.name) }
            }
        }
    }
    fun cancelPdf() { choosePages=false; menuDone?.invoke() }
    if (choosePages) AlertDialog(onDismissRequest=::cancelPdf,title={Text(prefs.tr("导出 PDF"))},text={
        Column {
            Text(prefs.tr("每个文件最多页数"))
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                choices.forEach { pages ->
                    ParkFilterChip(selected=limit==pages, onClick={limit=pages;editError=false}, label={
                        Text(if(pages==0)prefs.tr("不限") else prefs.tr("{value0} 页",mapOf("value0" to pages.toString())))
                    })
                }
            }
            if(editError) Text(prefs.tr("保存失败，请重试"))
            Text(prefs.tr("超过页数或单个文件过大时自动分成多个文件；导出在后台进行。"),style=MaterialTheme.typography.bodySmall)
        }
    },confirmButton={TextButton(onClick={
        scope.launch {
            if(runCatching { prefs.pdfLimit(limit) }.isSuccess){choosePages=false;run(ComicFormat.PDF,limit)}
            else editError=true
        }
    }) {Text(prefs.tr("导出"))}},dismissButton={TextButton(onClick=::cancelPdf) {Text(prefs.tr("取消"))}})
}
