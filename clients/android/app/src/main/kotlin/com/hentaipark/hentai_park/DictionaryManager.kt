package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import uniffi.park_ffi.DictionaryIndex

internal object DictionaryRepository {
    private val deferred = mutableSetOf<String>()
    private var guideSite: String? = null
    fun claim(site: String): Boolean {
        if (guideSite != null || site in deferred) return false
        guideSite = site
        return true
    }
    fun finish(site: String, later: Boolean) {
        if (guideSite == site) guideSite = null
        if (later) deferred.add(site)
    }
    var versions by mutableStateOf(emptyMap<Pair<String,String>,String>())
        private set
    var revision by mutableIntStateOf(0)
        private set
    suspend fun index(context: Context, prefs: ReaderPreferences): DictionaryIndex {
        val index = sourceCall(context,prefs.proxy) { service, request -> service.officialDictionaries(request) }
        try {
            versions = JSONArray(index.packages()).objects().associate {
                (it.getString("source") to it.getString("locale")) to it.getString("version")
            }
            return index
        } catch (e: Exception) { index.close(); throw e }
    }
    suspend fun install(context: Context, prefs: ReaderPreferences, site: String, locale: String, index: DictionaryIndex?) {
        val bytes = index?.let {
            sourceCall(context,prefs.proxy) { service, request -> service.officialDictionary(it,site,locale,request) }
        }
        withContext(Dispatchers.IO) { Dictionaries.install(context,prefs.store,site,locale,bytes) }
        revision++
    }
    suspend fun remove(prefs: ReaderPreferences, site: String, locale: String) {
        withContext(Dispatchers.IO) { Dictionaries.remove(prefs.store,site,locale) }
        revision++
    }
}

@Composable
internal fun DictionaryGuide(prefs: ReaderPreferences, source: String, name: String, active: Boolean) {
    val context = LocalContext.current
    val locale = prefs.copy.locale()
    val scope = rememberCoroutineScope()
    var open by remember(source,locale) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var manager by remember { mutableStateOf(false) }
    var bundled by remember(source,locale) { mutableStateOf(false) }
    val key = source to locale
    LaunchedEffect(active,source,locale,prefs.dictionaryReminders,prefs.ignoredDictionaries,DictionaryRepository.versions) {
        if (active && prefs.dictionaryReminders && source !in prefs.ignoredDictionaries && !manager && !open) {
            val available = try {
                withContext(Dispatchers.IO) { Dictionaries.availability(context,source,locale) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                failed = true
                open = DictionaryRepository.claim(source)
                return@LaunchedEffect
            }
            bundled = available.first
            if (!available.second && (bundled || key in DictionaryRepository.versions)) open = DictionaryRepository.claim(source)
        }
    }
    if (open) {
        DisposableEffect(source) { onDispose { DictionaryRepository.finish(source,false) } }
        fun finish(later: Boolean) { DictionaryRepository.finish(source,later); open = false; failed = false }
        fun run(action: suspend () -> Unit, later: Boolean) {
            if (busy) return
            busy = true
            scope.launch {
                try { action(); finish(later) } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true } finally { busy = false }
            }
        }
        AlertDialog(onDismissRequest = { if (!busy) finish(true) }, title = { Text(prefs.tr("下载标签翻译词库")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(name + " · " + (translationLanguages[translationCode(locale)] ?: locale))
                    Text(prefs.tr("仅下载本站当前语言的标签词库；可在“搜索与翻译”的“翻译包管理”中选择站点和语言，下载或删除词包。"))
                    if (busy) LinearProgressIndicator()
                    if (failed) {
                        Text(prefs.tr("翻译包安装失败，请重试"))
                    }
                    TextButton(enabled = !busy,onClick = { run({ prefs.ignoreDictionary(source) },true) }) { Text(prefs.tr("本站不再提醒")) }
                    TextButton(enabled = !busy,onClick = { run({ prefs.setDictionaryReminders(false) },true) }) { Text(prefs.tr("所有站点不再提醒")) }
                }
            }, confirmButton = { TextButton(enabled = !busy,onClick = {
                if (failed) { finish(true); manager = true } else run({
                    if (bundled) DictionaryRepository.install(context,prefs,source,locale,null)
                    else DictionaryRepository.index(context,prefs).use { DictionaryRepository.install(context,prefs,source,locale,it) }
                    android.widget.Toast.makeText(context,prefs.tr("翻译包已安装"),android.widget.Toast.LENGTH_SHORT).show()
                },false)
            }) { Text(prefs.tr(if (failed) "重试" else "立即下载")) } })
    }
    if (manager) DictionaryManager(prefs,source) { manager = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DictionaryManager(prefs: ReaderPreferences, initial: String? = null, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var inventory by remember { mutableStateOf<Dictionaries.Packs?>(null) }
    var names by remember { mutableStateOf(emptyMap<String,String>()) }
    var selection by rememberSaveable { mutableStateOf(initial) }
    var language by rememberSaveable { mutableStateOf(prefs.copy.locale()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf("") }
    var confirming by rememberSaveable { mutableStateOf(false) }
    val versions = DictionaryRepository.versions
    val revision = DictionaryRepository.revision
    val languages = remember { translationLanguages.mapKeys { (code,_) ->
        when (code) { "zh-CN" -> "zh-Hans"; "zh-TW" -> "zh-Hant"; else -> code }
    } }
    suspend fun loadInventory() {
        inventory = withContext(Dispatchers.IO) { Dictionaries.inventory(context,prefs.store) }
    }
    LaunchedEffect(Unit) { try {
        loadInventory()
        names = withContext(Dispatchers.IO) {
            context.assets.open("sources/index.json").bufferedReader().use {
                org.json.JSONObject(it.readText()).getJSONArray("sources").objects().associate { row ->
                    row.getString("key") to row.optString("name",row.getString("key"))
                }
            }
        }
    } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = prefs.tr("加载失败") } }
    fun operate(action: suspend () -> String) {
        if (busy) return
        busy = true; message = ""; progress = ""
        scope.launch {
            try { message = action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = prefs.tr("操作失败，请重试") }
            finally {
                try { loadInventory() } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message = prefs.tr("加载失败") }
                finally { busy = false; progress = "" }
            }
        }
    }
    val available = inventory?.let { it.bundled + it.installed + versions.keys }.orEmpty()
    val sites = available.map { it.first }.distinct().sorted()
    val site = selection?.takeIf { it in sites } ?: sites.firstOrNull()
    val locales = Dictionaries.locales.filter { (site to it) in available }
    val locale = language.takeIf { it in locales } ?: locales.firstOrNull() ?: language
    val key = site to locale
    val local by produceState<org.json.JSONObject?>(null,site,locale,revision) {
        value = null
        if (site != null) try { value = withContext(Dispatchers.IO) { Dictionaries.metadata(prefs.store,site,locale) } }
        catch (e: CancellationException) { throw e } catch (_: Exception) { message = prefs.tr("加载失败") }
    }
    val installed = inventory?.installed?.contains(key) == true
    val version = local?.optString("version")
    val update = versions[key]?.let { version == null || Dictionaries.newer(it,version) } ?: false
    val languageName = languages[locale] ?: locale
    val bundled = inventory?.bundled.orEmpty()
    val targets = (versions.keys + bundled).filter { it.second == locale }
    val allInstalled by produceState(false,inventory,versions,locale,revision) {
        value = false
        val installedKeys = inventory?.installed.orEmpty()
        if (targets.isNotEmpty() && installedKeys.containsAll(targets)) {
            try {
                value = withContext(Dispatchers.IO) { targets.all { pair ->
                    val remote = versions[pair]
                    remote == null || Dictionaries.metadata(prefs.store,pair.first,locale)?.getString("version")
                        ?.let { !Dictionaries.newer(remote,it) } == true
                } }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = prefs.tr("加载失败") }
        }
    }
    ModalBottomSheet(onDismissRequest = { if (!busy) close() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(prefs.tr("翻译包管理"), style = MaterialTheme.typography.titleLarge,
                fontFamily = androidx.compose.ui.text.font.FontFamily.Serif)
            Button(enabled = !busy && targets.isNotEmpty() && !allInstalled, onClick = { operate {
                val failures = mutableListOf<String>()
                var done = 0
                val index = try { DictionaryRepository.index(context,prefs) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { failures.add(prefs.tr("官方词包网络请求失败")); null }
                try {
                    val remotes = if (index == null) emptySet() else DictionaryRepository.versions.keys
                    val choices = (remotes + bundled).filter { it.second == locale }.sortedBy { it.first }
                    for ((i,pair) in choices.withIndex()) {
                        progress = "${i + 1} / ${choices.size}"
                        try {
                            DictionaryRepository.install(context,prefs,pair.first,locale,index.takeIf { pair in remotes })
                            done++
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { failures.add(pair.first) }
                    }
                } finally { index?.close() }
                listOfNotNull(prefs.tr("已安装 {count} 个词包",mapOf("count" to done.toString())),
                    failures.takeIf { it.isNotEmpty() }?.let { prefs.tr("未完成：{items}",mapOf("items" to it.joinToString("、"))) }).joinToString("\n")
            } }) { Text(if (allInstalled) prefs.tr("翻译包已安装") else prefs.tr("下载全部站点的 {language} 词包",mapOf("language" to languageName))) }
            if (site != null) {
                val displayName by produceState(names[site] ?: site,site,names) {
                    value = names[site] ?: site
                    try { value = org.json.JSONObject(sourceCall(context,prefs.proxy) { service, request ->
                        service.pluginDescription(site,request)
                    }).optString("name",value) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { /* 未安装的站点使用内置名称。 */ }
                }
                SettingChoice(prefs.tr("站点"),site,sites.associateWith { names[it] ?: it },!busy,summary=displayName) { selection = it }
                SettingChoice(prefs.tr("语言"),locale,locales.associateWith { languages[it] ?: it },!busy) { language = it }
                Text(prefs.tr("词包优先显示译文；未命中时按内容翻译开关处理，搜索与屏蔽仍使用原文"),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                local?.optJSONArray("provenance").objects().forEach {
                    Text(listOf("name","license","scope").map { field -> it.optString(field) }
                        .filter(String::isNotBlank).joinToString(" · "),style = MaterialTheme.typography.bodySmall)
                }
                if (key in bundled) Button(enabled = !busy && !installed,onClick = { operate {
                    DictionaryRepository.install(context,prefs,site,locale,null); prefs.tr("翻译包已安装")
                } }) { Text(prefs.tr(if (installed) "翻译包已安装" else "安装内置词包")) }
                if (key in versions) OutlinedButton(enabled = !busy && update,onClick = { operate {
                    DictionaryRepository.index(context,prefs).use { DictionaryRepository.install(context,prefs,site,locale,it) }
                    prefs.tr("翻译包已安装")
                } }) { Text(prefs.tr(if (update) "从官方仓库下载更新" else "翻译包已安装")) }
                if (installed) OutlinedButton(enabled = !busy,onClick = { confirming = true }) { Text(prefs.tr("移除词库")) }
            } else if (inventory != null) Text(prefs.tr("暂无可用词包，可使用内容翻译"))
            if (busy || inventory == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (progress.isNotEmpty()) Text(progress)
            if (message.isNotEmpty()) Text(message)
            ParkTool(prefs.tr("检查官方可用词包"), R.drawable.refresh_action, !busy) {
                operate {
                    DictionaryRepository.index(context,prefs).close()
                    prefs.tr("已更新可用词包列表")
                }
            }
        }
    }
    if (confirming && site != null) AlertDialog(onDismissRequest = { confirming = false },
        title = { Text(prefs.tr("移除词库")) },
        text = { Text(prefs.tr("移除 {site} 的 {language} 词库？",mapOf("site" to (names[site] ?: site),"language" to languageName))) },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text(prefs.tr("取消")) } },
        confirmButton = { TextButton(onClick = { confirming = false; operate {
            DictionaryRepository.remove(prefs,site,locale); prefs.tr("词库已移除")
        } }) { Text(prefs.tr("移除词库")) } })
}
