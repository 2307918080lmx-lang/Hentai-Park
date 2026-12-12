package com.hentaipark.hentai_park

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.*

internal class AppUpdateCheck {
    var requests by mutableIntStateOf(0)
        private set
    var loading by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)
    var checkedVersion by mutableStateOf<String?>(null)
    val canCheck get() = !loading

    fun check() {
        if (!canCheck) return
        notice = null
        loading = true
        requests++
    }
}

@Composable
internal fun ClientUpdates(prefs:ReaderPreferences,manual:Int,check:AppUpdateCheck,homeVisible:Boolean,pluginsVisible:Boolean,aboutVisible:Boolean,onReview:(List<PluginChange>)->Unit) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var resumed by remember {mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver{_,_->resumed=lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)}
        lifecycle.addObserver(observer)
        onDispose{lifecycle.removeObserver(observer)}
    }
    val current=remember{context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty()}
    val scope=rememberCoroutineScope()
    var release by remember{mutableStateOf<AppRelease?>(null)}
    var pending by remember{mutableStateOf(emptyList<PluginChange>())}
    var settings by remember{mutableStateOf(false)}
    var sessionManual by remember{mutableStateOf(false)}
    fun clearPending(){pending.forEach{it.close()};pending=emptyList()}
    DisposableEffect(Unit){onDispose {clearPending()}}
    DisposableEffect(release){val owned=release;onDispose{owned?.close()}}
    LaunchedEffect(manual){if(manual>0){settings=true;check.notice=null}}
    val onAbout by rememberUpdatedState(aboutVisible)
    val onPlugins by rememberUpdatedState(pluginsVisible)
    var fromAbout by remember { mutableStateOf(false) }
    LaunchedEffect(check.requests) {
        val explicit = check.requests > 0
        if (!explicit && (prefs.incognito || !prefs.autoAppUpdates)) return@LaunchedEffect
        fromAbout = explicit && onAbout
        sessionManual = explicit
        if (explicit) release = null
        fun canShowResult() = !explicit || if (fromAbout) onAbout else onPlugins
        check.loading = true
        check.notice = null
        try {
            val found = sourceCall(context, prefs.proxy) { service, request -> service.checkAppRelease(current, request) }
            if (found == null) {
                if (explicit && canShowResult()) check.notice = "软件已是最新版本"
            } else {
                val info = JSONObject(found.description(false, emptyList()))
                if (canShowResult() && (explicit || prefs.autoAppUpdates && prefs.ignoredAppVersion != info.getString("version"))) {
                    release = found
                } else found.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (explicit && canShowResult()) check.notice = "无法检查软件更新，请检查网络后重试"
        } finally {
            check.loading = false
            check.checkedVersion = current
        }
    }
    LaunchedEffect(Unit) {
        if (prefs.incognito || !prefs.autoSourceUpdates) return@LaunchedEffect
        try {
            sourceCall(context, prefs.proxy) { service, request -> service.checkPluginUpdates(request) }.use { changes ->
                clearPending()
                pending = changes.items().filter { change ->
                    val entry = JSONObject(change.description()).optJSONObject("entry")
                    val keep = prefs.autoSourceUpdates && (entry == null || prefs.ignoredPluginVersions.optString(entry.getString("key")) != entry.getString("version"))
                    if (!keep) change.close()
                    keep
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 启动时未取得官方清单，下次检查仍使用原有插件。
        }
    }
    val manualVisible = if (fromAbout) aboutVisible else pluginsVisible
    LaunchedEffect(manualVisible, sessionManual) {
        if (sessionManual && !manualVisible) release = null
    }
    if(release!=null && ((sessionManual && manualVisible)||(!sessionManual && homeVisible && prefs.autoAppUpdates))){
        ReleaseDialog(release!!,current,prefs,resumed){release=null}
    }else if(resumed && settings && pluginsVisible){
        AlertDialog(onDismissRequest={settings=false},title={Text(prefs.tr("软件更新"))},text={
            Column {
                for((app,label) in listOf(true to "启动时检查软件更新",false to "启动时检查插件更新")){
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        Text(prefs.tr(label),Modifier.weight(1f))
                        Switch(checked=if(app)prefs.autoAppUpdates else prefs.autoSourceUpdates,onCheckedChange={value->
                            scope.launch{try{prefs.updateChecks(app,value);if(!app && !value)clearPending()}
                                catch(e:CancellationException){throw e}catch(_:Exception){check.notice="保存失败，请重试"}}
                        })
                    }
                }
                if(check.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                check.notice?.let{Text(prefs.tr(it))}
            }
        },confirmButton={TextButton(enabled=check.canCheck,onClick=check::check){Text(prefs.tr("检查软件更新"))}},
            dismissButton={TextButton(onClick={settings=false}){Text(prefs.tr("返回"))}})
    }else if(resumed && pending.isNotEmpty() && release==null && homeVisible && prefs.autoSourceUpdates){
        val updates = remember(pending) {
            pending.mapNotNull { change ->
                JSONObject(change.description()).optJSONObject("entry")?.let { change to it }
            }.toMap()
        }
        var saving by remember(pending) { mutableStateOf(false) }
        var saveFailed by remember(pending) { mutableStateOf(false) }
        AlertDialog(onDismissRequest={if (!saving) clearPending()},title={Text(prefs.copy.text("发现 {count} 个插件更新",mapOf("count" to pending.size.toString())))},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(prefs.tr("确认后下载并安装以下官方插件，保留登录状态与设置。"))
                if (updates.isNotEmpty()) TextButton(enabled=!saving,onClick={
                    saving = true
                    scope.launch {
                        try {
                            prefs.ignorePluginUpdates(updates.values.associate { it.getString("key") to it.getString("version") })
                            pending = pending.filterNot { it in updates }
                            updates.keys.forEach { it.close() }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { saveFailed = true }
                        finally { saving = false }
                    }
                }) { Text(prefs.tr("不再提醒")) }
                if (saveFailed) Text(prefs.tr("无法保存提醒设置，请重试"))
            }},
            confirmButton={TextButton(enabled=!saving,onClick={val transfer=pending;pending=emptyList();onReview(transfer)}){Text(prefs.tr("预览"))}},
            dismissButton={TextButton(enabled=!saving,onClick={clearPending()}){Text(prefs.tr("稍后"))}})
    }
}

@Composable
private fun ReleaseDialog(release:AppRelease,current:String,prefs:ReaderPreferences,visible:Boolean,dismiss:()->Unit){
    val context=LocalContext.current
    val installer=remember{AppInstaller(context as Activity)}
    val abis=remember{Build.SUPPORTED_ABIS.toList()}
    val info=remember(release){JSONObject(release.description(prefs.copy.locale().startsWith("zh"),abis))}
    val version=info.getString("version")
    val scope=rememberCoroutineScope()
    var prepared by remember(release){mutableStateOf<String?>(null)}
    val pendingFile = remember(release) { AtomicReference<File?>(null) }
    fun discard() { pendingFile.getAndSet(null)?.delete() }
    DisposableEffect(release) { onDispose { discard() } }
    var job by remember{mutableStateOf<Job?>(null)}
    var message by remember{mutableStateOf<String?>(null)}
    var downloadFailed by remember(release){mutableStateOf(false)}
    var fraction by remember{mutableFloatStateOf(0f)}
    var savingReminder by remember(release) { mutableStateOf(false) }
    fun install(path:String){
        try {
            if (installer.install(path,version.substringBefore('+'))) {
                pendingFile.set(null)
                dismiss()
            } else message="需要安装权限"
        } catch(_:Exception){discard();downloadFailed=true;message="安装包校验失败，请重新下载";prepared=null}
    }
    fun openRelease() {
        try { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(info.getString("url")))); dismiss() }
        catch (_:Exception) { message="无法打开下载页面，请稍后重试" }
    }
    fun close(){job?.cancel();dismiss()}
    if(!visible)return
    AlertDialog(onDismissRequest={if (!savingReminder) close()},title={Text(prefs.tr(if(info.getBoolean("downgrade")) "发现官方最新版本" else "发现软件新版本"))},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
            Text(prefs.copy.text("当前版本：{current}，最新版本：{latest}",mapOf("current" to current,"latest" to version)))
            if(info.getBoolean("downgrade"))Text(prefs.tr("官方最新版本的版本号低于当前已安装版本。继续将回退版本号，请确认后再安装。"))
            info.optString("notes").takeIf{it.isNotBlank()}?.let{Text(it)}
            Text(prefs.tr(if(info.isNull("size"))"没有适合此设备的安装包，请前往官方发布页下载" else "确认后在应用内下载安装包，再由系统提示你确认安装。"))
            if(job!=null){Text(prefs.tr("正在下载并校验安装包…"));LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth())}
            message?.let{Text(prefs.tr(it))}
            if (downloadFailed && job == null) TextButton(onClick=::openRelease) { Text(prefs.tr("官方发布页")) }
            if (job == null && prepared == null) TextButton(enabled=!savingReminder,onClick={
                savingReminder = true
                scope.launch {
                    try { prefs.ignoreAppUpdate(version); dismiss() }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = "无法保存提醒设置，请重试" }
                    finally { savingReminder = false }
                }
            }) { Text(prefs.tr("不再提醒")) }
            if(message=="需要安装权限"){
                Text(prefs.tr("请在系统设置中允许安装此应用提供的更新，返回后点击“继续安装”。"))
                TextButton(onClick={try{installer.openPermission()}catch(_:Exception){message="无法打开安装权限设置，请重试"}}){Text(prefs.tr("打开安装权限设置"))}
            }
        }
    },dismissButton={TextButton(enabled=!savingReminder,onClick={close()}){Text(prefs.tr(if(job==null)"稍后" else "取消"))}},
        confirmButton={Button(enabled=job==null && !savingReminder,onClick={
            if(info.isNull("size")){
                openRelease()
            }else if(prepared!=null)install(prepared!!)
            else job=scope.launch{
                try {
                    fraction = 0f
                    downloadFailed = false
                    message = null
                    val path=sourceCall(context,prefs.proxy){_,r->release.prepareApk(abis,object:UpdateProgress{
                        override fun received(bytes:ULong,total:ULong){scope.launch{fraction=bytes.toFloat()/total.toFloat()}}
                    },r).also { pendingFile.set(File(it)) }}
                    prepared=path;install(path)
                }catch(e:CancellationException){discard();throw e}
                catch(_:SourceFailure.Unsupported){downloadFailed=true;message="安装包校验失败，请重新下载"}
                catch(_:Exception){downloadFailed=true;message="无法下载或安装更新，请重试或前往官方发布页"}
                finally {job=null}
            }
        }){Text(prefs.tr(if(info.isNull("size"))"官方发布页" else if(downloadFailed)"重试" else if(prepared==null)"下载并安装" else "继续安装"))}})
}
