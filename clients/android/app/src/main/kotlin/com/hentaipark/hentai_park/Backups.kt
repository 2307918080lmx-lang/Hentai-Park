package com.hentaipark.hentai_park

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.*
import uniffi.park_ffi.*

internal fun backupDirectory(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "backups")
internal fun backupTimestamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())

@Composable
internal fun StoragePathRow(prefs: ReaderPreferences, label: String, path: String) {
    val context = LocalContext.current
    ListItem(
        headlineContent = { Text(prefs.tr(label)) },
        supportingContent = { SelectionContainer { Text(path) } },
        trailingContent = {
            TextButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("", path))
            }) { Text(prefs.tr("复制")) }
        }
    )
}

@Composable
private fun BackupOption(title: String, selected: Boolean, enabled: Boolean = true, subtitle: String? = null, change: (Boolean) -> Unit) {
    val rowLineHeight = (16f + (LocalDensity.current.fontScale - 1f).coerceIn(0f, 0.8f) * 0.625f).sp
    Row(Modifier.fillMaxWidth().heightIn(min=if(subtitle==null) 56.dp else 64.dp)
        .toggleable(value=selected,enabled=enabled,role=Role.Checkbox,onValueChange=change)
        .padding(horizontal=16.dp,vertical=8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title,style=MaterialTheme.typography.bodyLarge.copy(fontSize=14.sp,lineHeight=rowLineHeight))
            if(subtitle!=null) Text(subtitle,style=MaterialTheme.typography.bodyMedium.copy(fontSize=14.sp,lineHeight=rowLineHeight),
                color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Checkbox(selected,null,enabled=enabled)
    }
}

@Composable
private fun BackupPassword(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = true, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
}

@Composable
private fun BackupScopeDialog(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit,
                              buttons: @Composable RowScope.() -> Unit) {
    Dialog(onDismissRequest=dismiss,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        val insetScale = (1f - (LocalDensity.current.fontScale - 1f).coerceIn(0f, 0.8f) / 1.6f)
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal=40.dp,vertical=24.dp),contentAlignment=Alignment.Center) {
            Surface(Modifier.width(maxWidth.coerceAtMost(560.dp)),shape=MaterialTheme.shapes.extraLarge,
                color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(top=24.dp * insetScale,bottom=24.dp)) {
                    Text(title,Modifier.padding(horizontal=24.dp * insetScale),style=MaterialTheme.typography.titleMedium.copy(fontSize=14.sp,lineHeight=16.sp))
                    Spacer(Modifier.height(16.dp))
                    Column(Modifier.weight(1f,fill=false).padding(horizontal=8.dp * insetScale).verticalScroll(rememberScrollState()),content=content)
                    Row(Modifier.fillMaxWidth().padding(horizontal=24.dp),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End),
                        verticalAlignment=Alignment.CenterVertically,content=buttons)
                }
            }
        }
    }
}

@Composable
internal fun Backups(store: ProgressStore, prefs: ReaderPreferences, restored: () -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    val dir = remember(context) { backupDirectory(context) }
    val scope = rememberCoroutineScope()
    var choose by rememberSaveable { mutableStateOf(false) }
    var library by rememberSaveable { mutableStateOf(true) }
    var settings by rememberSaveable { mutableStateOf(true) }
    var sources by rememberSaveable { mutableStateOf(true) }
    var credentials by rememberSaveable { mutableStateOf(false) }
    // 口令仅在当前对话框和活动请求中使用，不写入恢复状态。
    var encrypted by remember { mutableStateOf(true) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    fun closeExport() { choose=false; password=""; confirmation="" }
    var active by remember { mutableStateOf<Request?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val saver=rememberDocumentSaver { saved -> if(saved!=null) error=if(saved) "已保存" else "保存失败，请重试" }
    var restoreFile by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteFile by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var external by rememberSaveable { mutableStateOf<String?>(null) }
    var complete by remember { mutableStateOf(false) }
    var missing by remember { mutableStateOf(emptyList<RestoredSource>()) }
    var reviewing by remember { mutableStateOf(false) }
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> external=uri?.toString() }
    var revision by remember { mutableIntStateOf(0) }
    var files by remember { mutableStateOf(emptyList<File>()) }
    LaunchedEffect(revision,dir,prefs.backupRevision) {
        files = withContext(Dispatchers.IO) {
            if (!dir.exists()) emptyList() else dir.listFiles { f -> f.isFile && f.extension == "parkbak" }
                ?.sortedByDescending { it.name } ?: emptyList<File>().also { error = "加载失败" }
        }
    }
    DisposableEffect(Unit) { onDispose { active?.cancel() } }
    BackHandler { back() }
    val messages = remember { SnackbarHostState() }
    LaunchedEffect(error) {
        error?.let { key ->
            messages.showSnackbar(prefs.tr(key), withDismissAction = true, duration = SnackbarDuration.Long)
            error = null
        }
    }
    Box(Modifier.fillMaxSize().systemBarsPadding()) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
            item { Column {
            TextButton(onClick = back) { Text(prefs.tr("返回")) }
            Text(prefs.tr("备份与恢复"),style=MaterialTheme.typography.headlineSmall,fontFamily=FontFamily.Serif)
            TextButton(enabled=active==null,onClick = {
                credentials=false
                encrypted=true
                choose=true
            }) { Text(prefs.tr("创建备份")) }
            if (active!=null) LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(enabled=active==null,onClick={pick.launch(arrayOf("*/*"))}) {Text(prefs.tr("选择备份文件"))}
            val intervals=mapOf(0 to "关闭",12 to "每 12 小时",24 to "每天",72 to "每 3 天",168 to "每周")
            BackupChoice(prefs.tr("自动备份"),intervals.mapValues { prefs.tr(it.value) },prefs.backupHours) {
                scope.launch { if(runCatching { prefs.backupInterval(it) }.isFailure) error="保存失败，请重试" }
            }
            BackupChoice(prefs.tr("保留份数"),listOf(1,2,3,5,10).associateWith { it.toString() },prefs.backupKeep) {
                scope.launch { if(runCatching { prefs.backupRetention(it) }.isFailure) error="保存失败，请重试" }
            }
            Text(prefs.tr("新自动备份使用本机密钥加密，仅可在本机恢复。"), style=MaterialTheme.typography.bodySmall)
            if(prefs.backupFailed) Text(prefs.tr("导出失败，请重试"))
            StoragePathRow(prefs,"备份目录",dir.absolutePath)
            } }
            items(files,key={it.name}) { file ->
                var menu by remember { mutableStateOf(false) }
                ListItem(modifier=Modifier.clickable(enabled=active==null && !deleting){restoreFile=file.name},headlineContent={Text(file.name)},trailingContent={
                    Box {
                        TextButton(enabled=active==null && !deleting,onClick={menu=true}) { Text(prefs.tr("更多")) }
                        DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                            DropdownMenuItem(text={Text(prefs.tr("保存"))},onClick={
                                menu=false
                                scope.launch {
                                    try {
                                        val uri=withContext(Dispatchers.IO) { ExportFileProvider.grant(context,file) }
                                        saver(uri,file.name,"application/octet-stream")
                                    } catch(e:CancellationException) { throw e }
                                    catch (_:Exception) { error="操作失败，请重试" }
                                }
                            })
                            DropdownMenuItem(text={Text(prefs.tr("分享"))},onClick={
                                menu=false
                                val uri=ExportFileProvider.grant(context,file)
                                val send=Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM,uri)
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                context.startActivity(Intent.createChooser(send,prefs.tr("分享")))
                            })
                            DropdownMenuItem(text={Text(prefs.tr("删除"))},onClick={menu=false;deleteFile=file.name})
                        }
                    }
                })
            }
        }
        SnackbarHost(messages, Modifier.align(Alignment.BottomCenter))
    }
    if (choose) BackupScopeDialog(prefs.tr("备份内容"),::closeExport,content={
            BackupOption(prefs.tr("书库"),library,subtitle=prefs.tr("收藏、分类、阅读进度、历史")) { library=it }
            BackupOption(prefs.tr("应用设置"),settings) { settings=it }
            BackupOption(prefs.tr("站点列表与站点设置"),sources) { sources=it; if (!it) credentials=false }
            BackupOption(prefs.tr("站点登录与确认状态"),sources && credentials,sources) {
                credentials=it
                if (it) encrypted=true
            }
            if (sources && credentials) Text(prefs.tr("包括 Cookie、令牌、私有数据和敏感请求头。部分站点可能需要重新验证。"))
            BackupOption(prefs.tr("密码加密"),encrypted,!(sources && credentials)) { encrypted=it }
            if (encrypted) {
                Text(prefs.tr("请妥善保管密码，遗失后无法恢复备份。"))
                BackupPassword(prefs.tr("备份密码"),password) { password=it }
                BackupPassword(prefs.tr("确认备份密码"),confirmation) { confirmation=it }
                if (confirmation.isNotEmpty() && password!=confirmation)
                    Text(prefs.tr("两次输入的密码不一致"),color=MaterialTheme.colorScheme.error)
            } else Text(prefs.tr("未加密的备份可被他人直接读取。"),color=MaterialTheme.colorScheme.error)
    },buttons={
        TextButton(onClick=::closeExport,contentPadding=PaddingValues(horizontal=11.5.dp,vertical=4.dp)) {Text(prefs.tr("取消"))}
        val createLabel=prefs.tr("创建备份")
        Button(modifier=Modifier.semantics { contentDescription=createLabel },contentPadding=PaddingValues(horizontal=24.dp,vertical=4.dp),enabled=(library || settings || sources) &&
            (!encrypted || (password.isNotEmpty() && password==confirmation)),onClick={
        val secret = password.takeIf { encrypted }
        closeExport()
        error=null
        val selected=if(sources && credentials) BackupScope.WITH_CREDENTIALS else BackupScope.MANUAL
        val call=Request()
        active=call
        scope.launch {
            try {
                val name=withContext(Dispatchers.IO) { store.createBackup(dir.path,backupTimestamp(),selected,library,settings,sources,secret,call) }
                // 备份默认只留在应用私有目录，Android 11 起用户无法通过文件管理器访问；
                // 创建后立即交给系统保存对话框，取消不影响应用内已有的这份。
                revision++
                try {
                    val uri=withContext(Dispatchers.IO) { ExportFileProvider.grant(context,File(dir,name)) }
                    saver(uri,name,"application/octet-stream")
                } catch(e:CancellationException) { throw e }
                catch(_:Exception) { error="操作失败，请重试" }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_:Exception) { error="导出失败，请重试" }
            finally { call.close();active=null }
        }
    }) {Text(prefs.tr("创建"))}})
    deleteFile?.let { name ->
        AlertDialog(
            onDismissRequest={ if (!deleting) deleteFile=null },
            title={ Text(prefs.tr("删除备份？")) },
            text={ Text(name) },
            dismissButton={TextButton(enabled=!deleting,onClick={deleteFile=null}){Text(prefs.tr("取消"))}},
            confirmButton={TextButton(enabled=!deleting,onClick={
                deleting=true
                error=null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val file=File(dir,name)
                            require(file.canonicalFile==File(dir.canonicalFile,name) && file.name==name && file.extension=="parkbak")
                            check(file.isFile && file.delete())
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_:Exception) { error="删除失败，请重试" }
                    finally { deleting=false;deleteFile=null;revision++ }
                }
            }){Text(prefs.tr("删除"),color=MaterialTheme.colorScheme.error)}}
        )
    }
    if (restoreFile!=null || external!=null) {
        fun dismiss() {restoreFile=null;external=null;password=""}
        AlertDialog(onDismissRequest=::dismiss,title={Text(prefs.tr("恢复备份？"))},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(prefs.tr("备份会与当前数据合并：收藏与进度保留合并规则，设置会被覆盖；如果包含登录与确认状态，也会替换对应站点的当前会话。"))
                BackupPassword(prefs.tr("备份密码（本机或未加密备份留空）"),password) { password=it }
            }
        },confirmButton={TextButton(onClick={
            val secret=password.takeIf { it.isNotEmpty() }
            val name=restoreFile
            val uri=external?.let(Uri::parse)
            dismiss()
            error=null
            val call=Request()
            active=call
            scope.launch {
                try {
                    val suggestions = withContext(Dispatchers.IO) {
                        var temporary:File?=null
                        try {
                            val input=if (uri!=null) {
                                File.createTempFile("restore-",".parkbak",context.cacheDir).also { f ->
                                    temporary=f
                                    requireNotNull(context.contentResolver.openInputStream(uri)).use { src -> f.outputStream().use { src.copyTo(it) } }
                                }
                            } else File(dir,requireNotNull(name)).canonicalFile.also { require(it.parentFile==dir.canonicalFile) }
                            val script=context.assets.open("park_polyfills.js").bufferedReader().use {it.readText()}
                            scheduleRecovery(context,30_000)
                            store.restoreBackup(input.path,script,AndroidRecoveryBrowser,secret,call)
                        } finally { temporary?.delete() }
                    }
                    missing=suggestions
                    complete=true
                } catch (cancel:CancellationException) {throw cancel}
                catch (_:StorageException.InvalidBackup) {error="密码或本机密钥不匹配，或备份文件无效。"}
                catch (_:Exception) {error="恢复失败，请重试"}
                finally {call.close();active=null}
            }
        }) {Text(prefs.tr("恢复"))}},dismissButton={TextButton(onClick=::dismiss){Text(prefs.tr("取消"))}})
    }
    fun finishRestore() {
        complete=false
        if (missing.isEmpty()) restored() else reviewing=true
    }
    if (complete) AlertDialog(onDismissRequest=::finishRestore,title={Text(prefs.tr("恢复完成"))},
        confirmButton={TextButton(onClick=::finishRestore){Text(prefs.tr("确定"))}})
    if (reviewing && missing.isNotEmpty()) {
        val site=missing.first()
        key(site.key) {
            RestoredSourceReview(site,prefs) {
                missing=missing.drop(1)
                if(missing.isEmpty()) { reviewing=false;restored() }
            }
        }
    }
}

@Composable
private fun RestoredSourceReview(site: RestoredSource, prefs: ReaderPreferences, next: () -> Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var offer by remember { mutableStateOf<PluginOffer?>(null) }
    DisposableEffect(offer) { val snapshot=offer; onDispose { snapshot?.close() } }
    fun request(action: suspend () -> Unit) {
        if(busy) return
        busy=true;error=null
        scope.launch {
            try { action() }
            catch(e: CancellationException) { throw e }
            catch(_: Exception) { error="站点加载失败，请重试" }
            finally { busy=false }
        }
    }
    val proposal=offer
    if(proposal!=null) {
        PluginReview(prefs,proposal,busy,error,next) {
            request {
                sourceCall(context,prefs.proxy){s,r->s.confirmPlugin(proposal,AndroidRecoveryBrowser,r)}
                prefs.displayOrder.clear()
                next()
            }
        }
    } else {
        AlertDialog(onDismissRequest={if(!busy)next()},title={Text(site.key)},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(prefs.tr("未安装站点的设置已保留，安装后自动恢复"))
                Text(site.url)
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(prefs.tr(it)) }
            }},
            dismissButton={TextButton(onClick=next,enabled=!busy){Text(prefs.tr("跳过"))}},
            confirmButton={Button(enabled=!busy,onClick={
                request {
                    val version=context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty()
                    val candidate=sourceCall(context,prefs.proxy){s,r->s.previewPluginUrl(site.url,null,version,r)}
                    try {
                        val info=org.json.JSONObject(candidate.description())
                        require(info.optJSONObject("manifest")?.optString("key")==site.key && info.optJSONObject("existing")==null)
                        offer=candidate
                    } finally { if(offer!==candidate) candidate.close() }
                }
            }){Text(prefs.tr("安装"))}})
    }
}


@Composable
private fun BackupChoice(label:String,choices:Map<Int,String>,value:Int,select:(Int)->Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick={open=true}) { Text(label+" · "+choices[value].orEmpty()) }
        DropdownMenu(expanded=open,onDismissRequest={open=false}) {
            choices.forEach { (id,title) ->
                DropdownMenuItem(text={Text(title)},onClick={open=false;select(id)})
            }
        }
    }
}
