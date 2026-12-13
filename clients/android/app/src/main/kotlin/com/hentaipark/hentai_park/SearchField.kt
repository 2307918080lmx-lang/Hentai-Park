package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.SearchDictionary
import java.io.File

internal data class SuggestionSite(val key: String, val name: String)
private data class Suggestion(val site: String, val keyword: String, val label: String, val subtitle: String)

internal object Dictionaries {
    private data class Pack(val site: String, val locale: String, val modified: Long, val size: Long)
    private val cache = LinkedHashMap<Pack, SearchDictionary?>(8, .75f, true)
    private const val limit = 8 * 1024 * 1024
    private val sourceKey = Regex("[A-Za-z0-9_-]{1,100}")
    val locales = translationLanguages.keys.map { when (it) { "zh-CN" -> "zh-Hans"; "zh-TW" -> "zh-Hant"; else -> it } }
    private fun valid(site: String) = site.matches(sourceKey) && site != "_app"
    private fun directory(context: Context) = File(context.filesDir.canonicalFile, "park/tag_translations")
    private fun packFile(context: Context, site: String, locale: String): File {
        require(valid(site) && locale in locales)
        val identity = site.toByteArray().joinToString("") { "%02x".format(it) }
        val file = File(directory(context), "$identity/$locale.json")
        require(file.canonicalFile == file.absoluteFile)
        return file
    }

    data class Packs(val bundled: Set<Pair<String,String>>, val installed: Set<Pair<String,String>>)
    fun availability(context: Context, site: String, locale: String): Pair<Boolean,Boolean> {
        if (!valid(site) || locale !in locales) return false to false
        return ("$locale.json" in context.assets.list("tag_translations/$site").orEmpty()) to packFile(context,site,locale).isFile
    }
    fun inventory(context: Context, store: uniffi.park_ffi.ProgressStore): Packs {
        val bundled = buildSet {
            for (site in context.assets.list("tag_translations").orEmpty().filter(::valid)) {
                val assets = context.assets.list("tag_translations/$site").orEmpty()
                for (locale in locales) if ("$locale.json" in assets) add(site to locale)
            }
        }
        val installed = JSONArray(store.dictionaryInventory()).objects().map {
            it.getString("source") to it.getString("locale")
        }.toSet()
        return Packs(bundled, installed)
    }

    private fun forget(site: String, locale: String) {
        val keys = cache.keys.filter { it.site == site && it.locale == locale }
        keys.forEach { cache.remove(it)?.close() }
    }
    fun metadata(store: uniffi.park_ffi.ProgressStore, site: String, locale: String): JSONObject? {
        val bytes = store.installedDictionary(site,locale) ?: return null
        return JSONObject(bytes.toString(Charsets.UTF_8)).apply {
            require(getString("source") == site && getString("locale") == locale)
            val version = getString("version").split('.')
            require(version.size == 3 && version.all { it.toULongOrNull() != null })
            remove("tags")
        }
    }
    fun newer(candidate: String, previous: String): Boolean {
        val a = candidate.split('.').map(String::toULong)
        val b = previous.split('.').map(String::toULong)
        return a.indices.firstOrNull { a[it] != b[it] }?.let { a[it] > b[it] } ?: false
    }
    @Synchronized
    fun install(context: Context, store: uniffi.park_ffi.ProgressStore, site: String, locale: String, remote: ByteArray? = null) {
        val bytes = remote ?: context.assets.open("tag_translations/$site/$locale.json").use { it.readBytes() }
        store.installDictionary(site,locale,bytes)
        forget(site,locale)
    }
    @Synchronized
    fun remove(store: uniffi.park_ffi.ProgressStore, site: String, locale: String) {
        store.removeDictionary(site,locale)
        forget(site,locale)
    }

    private fun dictionary(context: Context, site: String, locale: String, bundled: Boolean): SearchDictionary? {
        if (!valid(site) || locale !in locales) return null
        val file = try { packFile(context,site,locale) } catch (_: java.io.IOException) { return null }
            catch (_: IllegalArgumentException) { return null }
        val installed = file.isFile && file.length() <= limit
        if (!installed && !bundled) return null
        val key = Pack(site, locale, if (installed) file.lastModified() else -1, if (installed) file.length() else 0)
        if (!cache.containsKey(key)) {
            val saved = if (installed) runCatching { SearchDictionary(file.readBytes(), site, locale) }.getOrNull() else null
            cache[key] = saved ?: if (installed) null else runCatching {
                context.assets.open("tag_translations/$site/$locale.json").use { SearchDictionary(it.readBytes(), site, locale) }
            }.getOrNull()
            while (cache.size > 8) cache.remove(cache.keys.first())?.close()
        }
        return cache[key]
    }

    @Synchronized
    fun translation(context: Context, site: String, locale: String, name: String, namespace: String): String? =
        dictionary(context,site,locale,false)?.translation(name,namespace)

    @Synchronized
    fun suggestions(context: Context, site: String, language: String, term: String): JSONArray {
        for(locale in listOf(language,"zh-Hans").distinct()) {
            val found = dictionary(context,site,locale,true)?.suggestions(term)?.let(::JSONArray)
            if (found != null && found.length() > 0) return found
        }
        return JSONArray()
    }
}

@Composable
internal fun SearchField(
    value: TextFieldValue, change: (TextFieldValue) -> Unit, sites: List<SuggestionSite>,
    prefs: ReaderPreferences, showSource: Boolean, focusOnEntry: FocusRequester?=null,
    label: String = "搜索", translatedHint: String? = null, submit: (String, String?) -> Unit,
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    // 关闭授权时改变协程键，同时取消等待中的请求并清空旧候选。
    val term = value.text.takeIf {
        prefs.onlineSearchSuggestions && !prefs.incognito && focused &&
            value.composition?.collapsed != false && it.isNotBlank() && !it.last().isWhitespace()
    }
    val results = remember(term, sites) { mutableStateMapOf<String,List<Suggestion>>() }
    LaunchedEffect(results, term, sites) {
        val keyword = term?.trim() ?: return@LaunchedEffect
        delay(300)
        val concurrent = Semaphore(4)
        for (site in sites) launch {
            try {
                val found = concurrent.withPermit {
                    sourceCall(context, prefs.proxy) { service, request ->
                        val dictionary = Dictionaries.suggestions(context, site.key, prefs.copy.locale(), keyword)
                        val args = JSONArray().put(keyword).put(JSONObject().put("dictionary", dictionary))
                        val response = service.browse(site.key, BrowseMethod.SEARCH_SUGGESTIONS, args.toString(), request)
                        response.confirmation?.close()
                        response.content?.let { JSONArray(it).objects() }.orEmpty().mapNotNull { row ->
                            val word = (row.opt("keyword") as? String)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                            val subtitle = listOf(if (showSource) site.name else "", row.optString("subtitle"))
                                .filter(String::isNotBlank).joinToString(" · ")
                            Suggestion(site.key, word, row.optString("label", word), subtitle)
                        }.distinctBy { it.keyword }.take(20)
                    }
                }
                ensureActive()
                results[site.key] = found
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* 单站候选失败不妨碍其他站或正式搜索。 */ }
        }
    }
    var clipboardError by remember { mutableStateOf<String?>(null) }
    fun search(keyword: String, site: String?) {
        clipboardError=null
        focus.clearFocus()
        submit(keyword, site)
    }
    val colors = MaterialTheme.colorScheme
    val hintText = translatedHint ?: prefs.tr(label)
    val largeFont = LocalConfiguration.current.fontScale > 1.3f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ParkGap.page, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ParkGap.s),
    ) {
        Surface(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp),
            shape = RoundedCornerShape(24.dp),
            color = colors.surfaceContainerHigh,
            border = BorderStroke(
                width = if (focused) 1.dp else 0.8.dp,
                color = if (focused) colors.primary else colors.outlineVariant,
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!largeFont) {
                    Icon(
                        painter = painterResource(R.drawable.search_action),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = colors.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.text.isEmpty()) {
                        Text(
                            text = hintText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = { clipboardError = null; change(it) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(focusOnEntry?.let { Modifier.focusRequester(it) } ?: Modifier)
                            .onFocusChanged { focused = it.isFocused },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(
                            onSearch = { if (value.composition?.collapsed != false) search(value.text.trim(), null) },
                        ),
                    )
                }
                if (showSource && value.text.isEmpty()) {
                    TextButton(
                        onClick = {
                            try {
                                val clip = context.getSystemService(android.content.ClipboardManager::class.java).primaryClip
                                val word = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                                if (word.isEmpty()) clipboardError = "剪贴板没有可粘贴的文字"
                                else {
                                    change(TextFieldValue(word, androidx.compose.ui.text.TextRange(word.length)))
                                    search(word, null)
                                }
                            } catch (_: SecurityException) {
                                clipboardError = "无法读取剪贴板，请重试或使用系统粘贴菜单"
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        Text(prefs.tr("粘贴"), style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
                    }
                } else if (value.text.isNotEmpty()) {
                    IconButton(onClick = { change(TextFieldValue()); clipboardError = null }) {
                        Icon(painterResource(R.drawable.close_action), prefs.tr("清空"), Modifier.size(18.dp))
                    }
                }
            }
        }
        if (largeFont) {
            FilledTonalIconButton(
                onClick = { search(value.text.trim(), null) },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(painterResource(R.drawable.search_action), prefs.tr("搜索"), Modifier.size(20.dp))
            }
        } else {
            FilledTonalButton(
                onClick = { search(value.text.trim(), null) },
                modifier = Modifier.heightIn(min = 48.dp),
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 14.dp),
            ) {
                Text(
                    text = prefs.tr("搜索"),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
    clipboardError?.let {
        Text(
            text = prefs.tr(it),
            modifier = Modifier.padding(horizontal = ParkGap.page, vertical = 2.dp),
            style = MaterialTheme.typography.bodySmall,
            color = colors.error,
        )
    }
    val rows = buildList {
        for (index in 0 until if (showSource) 10 else 20) for (site in sites) {
            results[site.key]?.getOrNull(index)?.let { if (size < 20) add(it) }
        }
    }
    if (term != null && rows.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 224.dp)) {
        items(rows) { item ->
            ListItem(headlineContent = { Text(item.label) },
                supportingContent = item.subtitle.takeIf(String::isNotEmpty)?.let { { Text(it) } },
                modifier = Modifier.clickable { search(item.keyword, item.site) })
        }
    }
}
