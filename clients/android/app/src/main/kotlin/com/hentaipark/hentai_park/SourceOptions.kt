package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import uniffi.park_ffi.CopyCatalog
import uniffi.park_ffi.SiteAccount

// 站点设置允许用 options 作为 values 的别名，两处显示共用同一份选项。
private fun JSONObject.settingChoices() = (optJSONArray("values") ?: optJSONArray("options")).objects()

@Composable
internal fun SourceOptions(source:String,prefs:ReaderPreferences,onSignedIn:(()->Unit)?=null,promptManaged:Boolean=false,
    openLogin:Boolean=false,disabled:Boolean=false,onSourceChanged:()->Unit={},leave:()->Unit){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var manifest by remember {mutableStateOf<JSONObject?>(null)}
    var options by remember {mutableStateOf(JSONObject())}
    var state by remember {mutableStateOf<SiteAccount?>(null)}
    var retry by remember {mutableIntStateOf(0)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf<String?>(null)}
    var edit by remember {mutableStateOf<JSONObject?>(null)}
    var document by rememberSaveable(source){mutableStateOf<String?>(null)}
    var webLogin by rememberSaveable(source){mutableStateOf(false)}
    var signing by remember {mutableStateOf(false)}
    var confirmManaged by rememberSaveable { mutableStateOf(false) }
    var pendingPrompt by rememberSaveable { mutableStateOf(promptManaged) }
    suspend fun refreshAccount(){
        options=JSONObject(sourceCall(context,prefs.proxy){s,r->
            if(disabled) s.pluginOptions(source,r) else s.sourceOptions(source,r)
        })
        if(!disabled && manifest?.optJSONObject("capabilities")?.optBoolean("status")==true)
            state=sourceCall(context,prefs.proxy){s,r->s.siteAccount(source,r)}
    }
    fun perform(action:suspend ()->Unit){
        if(busy)return
        busy=true;error=null
        scope.launch {
            try {action()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){error=sourceMessage(e)}
            finally{busy=false}
        }
    }
    fun save(key:String,value:Any){
        edit=null
        perform{
            val encoded=if(value is String)JSONObject.quote(value) else value.toString()
            val result=sourceCall(context,prefs.proxy){s,r->
                (if(disabled) s.setPluginOption(source,key,encoded,r) else s.setSourceOption(source,key,encoded,r))
                    .also { HomeSnapshots.invalidate(context, source) }
            }
            onSourceChanged()
            options=JSONObject(result)
        }
    }
    fun changeManaged(enabled:Boolean){
        confirmManaged=false
        perform {
            try {
                sourceCall(context,prefs.proxy){s,r->s.setManagedAccount(source,enabled,r); HomeSnapshots.invalidate(context, source)}
                onSourceChanged()
            }
            finally { refreshAccount() }
        }
    }
    LaunchedEffect(retry){
        busy=true;error=null
        try{
            val spec=JSONObject(sourceCall(context,prefs.proxy){s,r->
                if(disabled) s.pluginManifest(source,r) else s.sourceManifest(source,r)
            })
            manifest=spec
            refreshAccount()
        }catch(e:CancellationException){throw e}
        catch(e:Exception){error=sourceMessage(e)}
        finally{busy=false}
    }
    LaunchedEffect(pendingPrompt,busy,manifest) {
        if(pendingPrompt && !busy && manifest!=null && error==null){
            pendingPrompt=false
            if(manifest?.optJSONObject("account")?.optBoolean("managedAccount")==true) {
                if(options.optJSONObject("values")?.optBoolean("managedAccount")==true) changeManaged(true)
                else confirmManaged=true
            }
        }
    }
    val managedActive = !disabled && manifest?.optJSONObject("account")?.optBoolean("managedAccount")==true &&
        options.optJSONObject("values")?.optBoolean("managedAccount")==true
    var pendingLogin by rememberSaveable(source) { mutableStateOf(openLogin) }
    LaunchedEffect(pendingLogin, busy, manifest, managedActive) {
        val account = manifest?.optJSONObject("account")
        if (pendingLogin && !busy && error == null && account != null) {
            pendingLogin = false
            if (!managedActive && state?.loggedIn != true) {
                val url = account.optString("loginUrl")
                when {
                    account.optJSONArray("fields").objects().isNotEmpty() -> signing = true
                    url.isNotBlank() -> { webLogin = true; document = url }
                }
            }
        }
    }
    val copy=remember(manifest){CopyCatalog(prefs.copy.locale(),manifest?.optJSONObject("i18n")?.toString())}
    DisposableEffect(copy){onDispose{copy.close()}}
    fun label(s:String)=copy.text(s,emptyMap())
    BackHandler(onBack=leave)
    SettingsScrollPage(prefs, manifest?.optString("name") ?: source, leave) {
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let{Failure(it,prefs::tr){if(!busy)retry++}}
        manifest?.let { site->
            val homepage=site.optString("homepage")
            if(runCatching {allowedSiteDocument(java.net.URI(homepage),site)}.getOrDefault(false)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ParkTool(prefs.tr("打开原站"), R.drawable.open_external, !busy) {
                        try { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(homepage))) }
                        catch (_:android.content.ActivityNotFoundException) { error="无法打开原站，请稍后重试" }
                        catch (_:SecurityException) { error="无法打开原站，请稍后重试" }
                    }
                    if (!disabled) ParkTool(prefs.tr("站点主页"), R.drawable.nav_discovery, !busy) {
                        webLogin = false
                        document = homepage
                    }
                    if (!disabled && site.optJSONObject("account") == null) ParkTool(prefs.tr("登录"), R.drawable.nav_account) {
                        try{context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(homepage)))}
                        catch(_:android.content.ActivityNotFoundException){error="无法打开链接"}
                    }
                }
            }
        }
        if(!disabled) manifest?.optJSONObject("account")?.let{account->
            val fields=account.optJSONArray("fields").objects()
            val signed=state?.loggedIn==true
            if (signed || managedActive || fields.isNotEmpty() || account.optString("loginUrl").isNotBlank()) {
                SettingsGroup(prefs.tr("站点账号")) {
                    SettingsInset {
                        if(signed){
                            Text(state?.name?.takeIf{it.isNotBlank()} ?: prefs.tr("已登录"))
                            OutlinedButton(enabled=!busy,onClick={perform{
                                sourceCall(context,prefs.proxy){s,r->s.signOut(source,r); HomeSnapshots.invalidate(context, source)}
                                onSourceChanged()
                                state=null
                                refreshAccount()
                            }}){Text(prefs.tr("退出"))}
                        }else if(managedActive){
                            Text(prefs.tr("专用账号尚未就绪。重试会继续使用已保存的账号，不会重复创建。"))
                            Button(enabled=!busy,onClick={changeManaged(true)}) {
                                Text(prefs.tr(if(busy) "正在准备专用账号…" else "重试专用账号"))
                            }
                        }else if(fields.isNotEmpty() || account.optString("loginUrl").isNotBlank()){
                            val loginUrl=account.optString("loginUrl")
                            Text(prefs.tr("登录信息会发送给原站，登录会话会保存在本机。"))
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if(loginUrl.isNotBlank()) ParkTool(prefs.tr("网页登录"), R.drawable.settings_network, !busy) {
                                    webLogin=true
                                    document=loginUrl
                                }
                                if(fields.isNotEmpty()) ParkTool(prefs.tr("登录"), R.drawable.nav_account, !busy) { signing = true }
                            }
                        }
                    }
                }
            }
        }
        val specs=manifest?.optJSONArray("settings").objects()
        val values=options.optJSONObject("values") ?: JSONObject()
        if (specs.isNotEmpty()) SettingsGroup(prefs.tr("站点设置")) {
            specs.forEachIndexed { index, spec ->
                if (index > 0) SettingsDivider()
                val key=spec.getString("key")
                val title=label(spec.optString("label",key))
                val value=values.opt(key) ?: spec.opt("default")
                val managed=key=="managedAccount" && manifest?.optJSONObject("account")?.optBoolean("managedAccount")==true
                val type=spec.optString("type","text")
                if(type=="switch"){
                    SettingsSwitch(title, value == true, !busy && (!managed || !disabled)) {
                        if(!managed) save(key,it) else if(it) confirmManaged=true else changeManaged(false)
                    }
                }else{
                    val current=when{
                        type=="password" || spec.optBoolean("secret")->if(key in options.optJSONArray("configured").strings()) "••••••" else prefs.tr("未设置")
                        type=="select"->spec.settingChoices().find{it.opt("value")==value}?.optString("label")?.let(::label).orEmpty()
                        else->value?.takeUnless{it==JSONObject.NULL}?.toString().orEmpty()
                    }
                    SettingAction(title, current.takeIf(String::isNotBlank), !busy) { edit = spec }
                }
            }
        }
        PluginMaintenance(source,prefs,leave){retry++}
    }
    edit?.let{spec->
        val key=spec.getString("key")
        val secret=spec.optString("type")=="password" || spec.optBoolean("secret")
        var draft by remember(key){mutableStateOf(if(secret) "" else options.optJSONObject("values")?.optString(key,spec.optString("default")).orEmpty())}
        val choices=spec.optString("type")=="select"
        AlertDialog(onDismissRequest={edit=null},title={Text(label(spec.optString("label",key)))},text={
            if(choices)Column(Modifier.verticalScroll(rememberScrollState())){
                for(choice in spec.settingChoices())
                    TextButton(onClick={save(key,choice.get("value"))}){Text(label(choice.optString("label",choice.optString("value"))))}
            }else OptionField(draft,{draft=it},label(spec.optString("label",key)),secret)
        },confirmButton={if(!choices)TextButton(onClick={save(key,draft)}){Text(prefs.tr("保存"))}},
            dismissButton={TextButton(onClick={edit=null}){Text(prefs.tr("取消"))}})
    }
    document?.let { address->manifest?.let { site->
        SiteDocumentPage(source,site,address,webLogin,prefs,{document=null; if(openLogin) leave()}){
            document=null
            if(webLogin) perform{refreshAccount();if(state?.loggedIn==true)onSignedIn?.invoke()}
        }
    }}
    if(signing){
        val account=manifest!!.getJSONObject("account")
        val fields=account.optJSONArray("fields").objects()
        val input=remember{mutableStateMapOf<String,String>()}
        var warning by remember {mutableStateOf<String?>(null)}
        fun submit() {
            val submitted=input.toMap();input.clear();signing=false
            perform{
                state=sourceCall(context,prefs.proxy){s,r->s.signIn(source,submitted,r).also { HomeSnapshots.invalidate(context, source) }}
                if(state?.loggedIn==true)onSignedIn?.invoke()
            }
        }
        val dismissLogin: () -> Unit = {
            signing = false
            if (openLogin) leave()
        }
        AlertDialog(onDismissRequest=dismissLogin,title={Text(label(account.optString("title").ifBlank{"登录"}))},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text(prefs.tr("登录信息会发送给原站，登录会话会保存在本机。"))
                account.optString("hint").takeIf{it.isNotBlank()}?.let{Text(label(it))}
                TextButton(onClick={
                    try {
                        val raw=context.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.takeIf{it.itemCount>0}?.getItemAt(0)?.text?.toString().orEmpty()
                        val keys=fields.map {it.getString("key")}
                        val values=pastedAccountFields(raw,keys,account.optString("type"))
                        if(values.isEmpty()) warning=when(account.optString("type")) {
                            "cookies"->"没有在剪贴板里识别到 Cookie";"session"->"授权会话格式无效";else->"没有在剪贴板里识别到账号和密码"
                        } else {
                            input.putAll(values);warning=null
                            if(fields.all{it.optBoolean("optional") || !input[it.getString("key")].isNullOrBlank()}) submit()
                        }
                    } catch(_:SecurityException){warning="无法读取剪贴板，请重试"}
                }){Text(prefs.tr("从剪贴板识别"))}
                warning?.let{Text(prefs.tr(it))}
                for(field in fields){
                    val key=field.getString("key")
                    OptionField(input[key].orEmpty(),{input[key]=it},label(field.optString("label",key)),
                        false)
                }
            }
        },confirmButton={TextButton(enabled=input.values.any{it.isNotBlank()} &&
            fields.all{it.optBoolean("optional") || !input[it.getString("key")].isNullOrBlank()},onClick=::submit){Text(prefs.tr("登录"))}},dismissButton={TextButton(onClick=dismissLogin){Text(prefs.tr("取消"))}})
    }
    if(confirmManaged)AlertDialog(onDismissRequest={confirmManaged=false},title={Text(prefs.tr("启用专用自动维护账号？"))},
        text={Text(prefs.tr("启用后将自动向哔咔注册一个专用账号。账号和密码只保存在本机，登录过期后自动重新登录；失败重试会复用同一账号。已有手动账号不会被替换。"))},
        confirmButton={TextButton(onClick={changeManaged(true)}){Text(prefs.tr("确认并注册"))}},
        dismissButton={TextButton(onClick={confirmManaged=false}){Text(prefs.tr("取消"))}})
}

@Composable
internal fun SourceReadFailure(source:String,reason:String,prefs:ReaderPreferences,retry:()->Unit){
    if(reason=="网络连接失败") {
        var network by rememberSaveable {mutableStateOf(false)}
        val scope=rememberCoroutineScope()
        var writing by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        Failure(reason,prefs::tr,retry)
        TextButton(onClick={network=true}){Text(prefs.tr("网络设置"))}
        if(network) AlertDialog(onDismissRequest={if(!writing) network=false},title={Text(prefs.tr("网络设置"))},text={Column {
            NetworkSettingsFields(prefs,!writing,{error="代理地址格式无效，请填写主机:端口"}){write->
                if(!writing) {
                    writing=true
                    scope.launch {try {write();error=null} catch(e:CancellationException){throw e}
                        catch(_:Exception){error="保存失败，请重试"} finally{writing=false}}
                }
            }
            error?.let{Text(prefs.tr(it))}
        }},confirmButton={TextButton(enabled=!writing,onClick={network=false}){Text(prefs.tr("返回"))}})
        return
    }
    if(reason!="这个站点需要登录后才能浏览"){
        Failure(reason,prefs::tr,retry);return
    }
    var login by remember {mutableStateOf(false)}
    Text(prefs.tr(reason))
    TextButton(onClick={login=true}){Text(prefs.tr("去登录"))}
    if(login)androidx.compose.ui.window.Dialog(onDismissRequest={login=false}){
        Surface(shape=MaterialTheme.shapes.large){
            SourceOptions(source,prefs,onSignedIn={login=false;retry()}){login=false}
        }
    }
}

@Composable
private fun OptionField(value:String,change:(String)->Unit,label:String,secret:Boolean){
    OutlinedTextField(value,change,Modifier.fillMaxWidth(),singleLine=true,label={Text(label)},
        visualTransformation=if(secret)PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions=KeyboardOptions(autoCorrectEnabled=false,keyboardType=if(secret)KeyboardType.Password else KeyboardType.Text))
}
