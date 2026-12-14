package com.hentaipark.hentai_park

import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import uniffi.park_ffi.*

/** 下载项的视频导出：记住已授权来源与阶段，系统选择期间进程被重建后仍能完成。 */
private data class VideoExport(val chapter: String, val quality: Int = 0, val source: String = "",
                               val name: String = "", val gallery: Boolean = false, val stage: String = "prepare")

private val VideoExportSaver = listSaver<VideoExport?, Any>(
    save = { value -> value?.let { listOf(it.chapter,it.quality,it.source,it.name,it.gallery,it.stage) } ?: emptyList() },
    restore = { saved -> if(saved.isEmpty()) null
        else VideoExport(saved[0] as String,saved[1] as Int,saved[2] as String,saved[3] as String,
            saved[4] as Boolean,saved[5] as String) })

private class PreparedVideo {
    var uri: Uri = Uri.EMPTY
    var name: String = ""
    var gallery: Boolean = false
}

@Composable
internal fun rememberDownloadInfo(store: ProgressStore, row: LibraryWork, online: Boolean): DownloadRowInfo? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val info by produceState<DownloadRowInfo?>(null, store, row, lifecycle, online) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                value = try { withContext(Dispatchers.IO) { store.downloadRowInfo(row.source, row.workId) } }
                catch (_: StorageException) { null }
                if (!online || value?.status !in listOf(0, 1)) break
                delay(1500)
            } while (isActive)
        }
    }
    return info
}

@Composable
internal fun DownloadTaskStatus(row: LibraryWork, info: DownloadRowInfo?, online: Boolean,
                               prefs: ReaderPreferences, sourceBadge: @Composable () -> Unit) {
    val context = LocalContext.current
    val known = info != null && info.total > 0uL
    val fraction = if (known) (info!!.done.toDouble()/info.total.toDouble()).coerceIn(0.0,1.0).toFloat() else 0f
    val progress = if (known && row.media == "video") "${(fraction*100).roundToInt()}%"
        else if (known) "${info!!.done}/${info.total}" else ""
    val bytes = info?.bytes?.takeIf { it > 0uL }?.let { Formatter.formatShortFileSize(context,it.toLong()) }
    val state = info?.status ?: row.downloadStatus
    val status = when (state) {
        0 -> prefs.tr(if (!online && prefs.downloadWifiOnly) "等待 Wi-Fi" else "等待中")
        1 -> when {
            !known -> prefs.tr("准备中…")
            row.media=="video" -> listOfNotNull(progress,bytes).joinToString(" · ")
            else -> prefs.tr(if(row.media=="novel") "{value0}/{value1} 章" else "{value0}/{value1} 页",
                mapOf("value0" to info!!.done.toString(), "value1" to info.total.toString()))
        }
        2 -> prefs.tr("已暂停 {value0}",mapOf("value0" to progress)).trimEnd()
        3 -> prefs.tr(if(row.source=="local") "本地导入{value0}" else "已完成{value0}",mapOf("value0" to bytes?.let { " · $it" }.orEmpty()))
        4 -> prefs.tr("失败：{value0}",mapOf("value0" to info?.error.orEmpty()))
        else -> prefs.tr("未完成")
    }
    val chapters = if (info != null && info.chapters.size > 1)
        prefs.tr(if (row.media=="video") "{value0}/{value1} 集" else "{value0}/{value1} 章",
            mapOf("value0" to info.completed.size.toString(), "value1" to info.chapters.size.toString())) else null
    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        sourceBadge()
        Text(listOfNotNull(status,chapters).joinToString(" · "),style=MaterialTheme.typography.bodySmall,
            color=if(state==4) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if(state==1 || state==2 && known) {
        if(known) LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth().height(3.dp),
            strokeCap=androidx.compose.ui.graphics.StrokeCap.Butt, gapSize=0.dp, drawStopIndicator={})
        else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
internal fun DownloadTaskAction(store: ProgressStore, row: LibraryWork, state: Int?, prefs: ReaderPreferences) {
    if (state != 1 && state != 2 && state != 4) return
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var saving by remember(row) { mutableStateOf(false) }
    FilledTonalIconButton(enabled=!saving,onClick={
            saving=true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { store.setDownloadQueued(row.source,row.workId,state!=1) }
                    DownloadChanges.notifyQueued()
                } catch (_:StorageException) {
                    android.widget.Toast.makeText(context, prefs.tr("保存失败，请重试"), android.widget.Toast.LENGTH_SHORT).show()
                }
                finally { saving=false }
            }
    }) {
        Icon(painterResource(if (state == 1) R.drawable.pause_action else R.drawable.play_action),
            prefs.tr(if (state == 1) "暂停" else "继续"), Modifier.size(20.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadTaskMenu(store: ProgressStore, row: LibraryWork, info: DownloadRowInfo?, prefs: ReaderPreferences,
                             chapters: () -> Unit, delete: () -> Unit, changed: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var menu by rememberSaveable { mutableStateOf(false) }
    var categories by rememberSaveable { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var videoError by remember { mutableStateOf(false) }
    var loaded by remember(info,menu) { mutableStateOf(info) }
    var attempt by remember { mutableIntStateOf(0) }
    var loadFailed by remember { mutableStateOf(false) }
    val handset=LocalConfiguration.current.smallestScreenWidthDp<600
    var video by rememberSaveable(stateSaver = VideoExportSaver) { mutableStateOf<VideoExport?>(null) }
    val videoBusy = sharing || video != null
    fun videoDone() { video = null }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if(granted) video=video?.copy(stage="save")
        else {
            android.widget.Toast.makeText(context,prefs.tr("需要存储权限才能保存视频"),android.widget.Toast.LENGTH_LONG).show()
            videoError=true;videoDone()
        }
    }
    val saver=rememberDocumentSaver { saved ->
        when(saved) {
            true -> {
                android.widget.Toast.makeText(context,prefs.tr("已保存"),android.widget.Toast.LENGTH_SHORT).show()
                videoDone();menu=false
            }
            false -> { videoError=true;videoDone() }
            else -> videoDone()
        }
    }
    LaunchedEffect(video) {
        val job=video ?: return@LaunchedEffect
        try {
            when(job.stage) {
                "prepare" -> {
                    val prepared=PreparedVideo()
                    withContext(Dispatchers.IO) {
                        prepared.uri=ExportFileProvider.grantVideo(context,store,ChapterKey(row.source,row.workId,job.chapter))
                        val file=prepared.uri.lastPathSegment.orEmpty()
                        val extension=file.substringAfterLast('.',"").lowercase()
                        val stem=exportStem(row.title)+if(job.quality>0) "_${job.quality}p" else ""
                        // HLS 归档交给系统保存对话框；其余按系统认识的类型写入媒体库。
                        prepared.name=if(extension=="m3u8") "$stem.zip" else "$stem.$extension"
                        prepared.gallery=extension!="m3u8" && videoExport(prepared.name,extension)!=null
                    }
                    video=job.copy(source=prepared.uri.toString(),name=prepared.name,gallery=prepared.gallery,
                        stage=if(!prepared.gallery) "pick" else if(needsLegacyStoragePermission(context)) "permission" else "save")
                }
                "permission" -> {
                    video=job.copy(stage="permission-wait")
                    permission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
                "save" -> {
                    withContext(Dispatchers.IO) {
                        val media=requireNotNull(videoExport(job.name,job.name.substringAfterLast('.',"").lowercase()))
                        saveToGallery(context,media) { requireNotNull(context.contentResolver.openInputStream(Uri.parse(job.source))) }
                    }
                    android.widget.Toast.makeText(context,prefs.tr("已保存到相册"),android.widget.Toast.LENGTH_SHORT).show()
                    videoDone();menu=false
                }
                "pick" -> {
                    video=job.copy(stage="wait")
                    saver(Uri.parse(job.source),job.name,if(job.name.endsWith(".zip")) "application/zip" else "application/octet-stream")
                }
            }
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { videoError=true;videoDone() }
    }
    IconButton(onClick={menu=true;videoError=false}) {
        Icon(painterResource(R.drawable.more_action),prefs.tr("更多"),Modifier.rotate(if(handset) 90f else 0f))
    }
    if(categories) FavoriteCategories(store,prefs,row.source,row.workId,{categories=false}) { ids ->
        withContext(Dispatchers.IO) { store.setDownloadCategories(row.source,row.workId,ids) }
        categories=false
        changed()
    }
    if(!menu) return
    LaunchedEffect(loaded,attempt) {
        if(loaded==null) {
            loadFailed=false
            try { loaded=withContext(Dispatchers.IO) { store.downloadRowInfo(row.source,row.workId) } }
            catch(_:StorageException) { loadFailed=true }
        }
    }
    ModalBottomSheet(onDismissRequest={menu=false},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            ListItem(headlineContent={Text(row.title,style=MaterialTheme.typography.titleMedium)})
            val task=loaded
            if(task==null) {
                if(loadFailed) Failure("加载失败",prefs::tr) { attempt++ } else LinearProgressIndicator(Modifier.fillMaxWidth())
                return@Column
            }
            if(task.chapters.size>1) ListItem(headlineContent={Text(prefs.tr(if(row.media=="video") "管理分集" else "管理章节"))},
                modifier=Modifier.clickable { menu=false;chapters() })
            ListItem(headlineContent={Text(prefs.tr("分类"))},modifier=Modifier.clickable { menu=false;categories=true })
            if(row.media=="comic" && task.completed.isNotEmpty()) ComicExports(row,prefs) { menu=false }
            if(row.media=="video") {
                val missing=task.chapters.filter { it.id !in task.completed }
                if(missing.isNotEmpty()) {
                    val book=DownloadBook(row.source,row.workId,row.title,row.media,row.contentDomain ?: row.media,null,null)
                    WorkDownload(store,book,missing,prefs,selectedOnly=true,buttonLabel="选择下载线路") { menu=false;changed() }
                }
                val chapter=task.chapters.singleOrNull()?.takeIf { it.id in task.completed }
                if(chapter!=null) {
                    ListItem(headlineContent={Text(prefs.tr("导出视频文件"))},modifier=Modifier.clickable(enabled=!videoBusy) {
                        videoError=false
                        video=VideoExport(chapter.id,task.videoQuality?.toInt() ?: 0)
                    })
                    ListItem(headlineContent={Text(prefs.tr("分享"))},modifier=Modifier.clickable(enabled=!videoBusy) {
                        videoError=false;sharing=true
                        scope.launch {
                            try {
                                val uri=withContext(Dispatchers.IO) {
                                    ExportFileProvider.grantVideo(context,store,ChapterKey(row.source,row.workId,chapter.id))
                                }
                                val share=Intent(Intent.ACTION_SEND).setType(context.contentResolver.getType(uri))
                                    .putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                context.startActivity(Intent.createChooser(share,prefs.tr("分享")))
                                menu=false
                            } catch(e:CancellationException) { throw e }
                            catch(_:Exception) { videoError=true }
                            finally { sharing=false }
                        }
                    })
                    if(videoBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if(videoError) Text(prefs.tr("导出失败，请重试"))
                }
            }
            ListItem(headlineContent={Text(prefs.tr("删除"))},modifier=Modifier.clickable { menu=false;delete() })
        }
    }
}
