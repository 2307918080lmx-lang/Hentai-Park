package com.hentaipark.hentai_park

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import org.json.JSONObject
import uniffi.park_ffi.DownloadBook
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SourceImages

internal fun articleLinks(item: JSONObject, site: JSONObject): List<Pair<String, String>> {
    if (site.optJSONObject("capabilities")?.optBoolean("searchLink") != true) return emptyList()
    return item.optJSONArray("tagLinks").objects().mapNotNull { tag ->
        val name = (tag.opt("name") as? String)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val url = tag.opt("url") as? String ?: return@mapNotNull null
        val address = webAddress(url) ?: return@mapNotNull null
        if (address.scheme == "https" && site.includesLinkHost(address.host)) name to url else null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FeedArticle(
    store: ProgressStore, prefs: ReaderPreferences, source: String, id: String, site: JSONObject,
    catalog: List<JSONObject>, preview: JSONObject?, detail: JSONObject?, summary: JSONObject?, favorite: Boolean,
    setFavorite: (Boolean) -> Unit, images: SourceImages?, failure: String?,
    visibilityAction: (@Composable () -> Unit)? = null, retry: () -> Unit,
) {
    val context = LocalContext.current
    val dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    val list = rememberLazyListState()
    val title = detail?.optString("title") ?: preview?.optString("title").orEmpty()
    val blocks = remember(detail) { detail?.optJSONArray("blocks").objects() }
    val media = remember(blocks) { blocks.filter { it.optString("type") in setOf("image", "video") } }
    val links = remember(detail, site) { detail?.let { articleLinks(it, site) }.orEmpty() }
    var translation by rememberSaveable(source, id) { mutableStateOf(PageTranslation.Default) }
    var selected by rememberSaveable(source, id) { mutableStateOf<Int?>(null) }
    var destination by rememberSaveable(source, id) { mutableStateOf<String?>(null) }
    val navigate: (JSONObject) -> Unit = { destination = it.toString() }
    destination?.let { target ->
        BackHandler { destination = null }
        key(target) { DetailDestination(store, prefs, source, site, catalog, JSONObject(target)) { destination = null } }
        return
    }
    selected?.takeIf { it in media.indices }?.let { index ->
        BackHandler { selected = null }
        DetailGallery(source, id, title, media, index, images, prefs) { selected = it }
        return
    }
    UseReaderToolbar()
    val book = DownloadBook(source, id, title, "article", site.optString("category"),
        summary?.optString("cover")?.takeIf(String::isNotBlank), null)
    val address = webAddress(detail?.optString("url").orEmpty())?.takeIf { it.scheme == "https" }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        ParkBackButton(prefs) { dispatcher?.onBackPressed() }
        ParkBarTitle(site.optString("name", source))
        visibilityAction?.invoke()
        if (address != null) IconButton(onClick = {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, address))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, prefs.tr("无法打开原站，请稍后重试"), Toast.LENGTH_SHORT).show()
            } catch (_: SecurityException) {
                Toast.makeText(context, prefs.tr("无法打开原站，请稍后重试"), Toast.LENGTH_SHORT).show()
            }
        }) { Icon(painterResource(R.drawable.open_external), prefs.tr("打开原站")) }
        PageTranslationAction(prefs, translation, true) { translation = it }
        if (detail != null) BundleDownload(store, prefs, book)
        else IconButton(enabled = false, onClick = {}) { Icon(painterResource(R.drawable.nav_downloads), prefs.tr("下载")) }
        if (summary != null) {
            WorkFavoriteAction(store, prefs, source, id, summary, favorite, catalog, setFavorite, navigate) { enabled, toggle ->
                IconButton(enabled = enabled, onClick = toggle) {
                    Icon(painterResource(if (favorite) R.drawable.favorites_selected else R.drawable.nav_favorites),
                        prefs.tr(if (favorite) "取消应用内收藏" else "应用内收藏"))
                }
            }
        } else IconButton(enabled = false, onClick = {}) {
            Icon(painterResource(R.drawable.nav_favorites), prefs.tr("应用内收藏"))
        }
        Spacer(Modifier.width(8.dp))
    }
    if (failure != null) { SourceReadFailure(source, failure, prefs, retry); return }
    if (detail == null) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return }
    val translating = translation.enabled(prefs)
    val body = MaterialTheme.typography.bodyLarge
    val bodyStyle = with(LocalDensity.current) {
        // 系统大字对不同字号采用非线性缩放。正文行高跟随实际字级，字距使用布局单位。
        body.copy(lineHeight = 1.65.em, letterSpacing = body.letterSpacing.value.dp.toSp())
    }
    LazyColumn(state = list, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        item(key = "title") {
            RemoteText(title, translating, prefs, MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Serif))
            detail.optString("uploaded").takeIf(String::isNotBlank)?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(16.dp))
        }
        itemsIndexed(blocks) { _, block ->
            when (val type = block.optString("type")) {
                "text" -> {
                    RemoteText(block.optString("text"), translating, prefs,
                        bodyStyle, selectable = true)
                    Spacer(Modifier.height(12.dp))
                }
                "image", "video" -> {
                    val index = media.indexOf(block)
                    val open = Modifier.fillMaxWidth().clickable { selected = index }
                    if (type == "image") PostPicture(source, images, block, title, prefs, open)
                    else Box(open.aspectRatio(16f / 9).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                        contentAlignment = Alignment.Center) {
                        block.optString("preview").takeIf(String::isNotBlank)?.let {
                            OnlinePicture(images, it, title, prefs, modifier = Modifier.fillMaxSize())
                        }
                        Icon(painterResource(R.drawable.play_action), prefs.tr("播放视频"), Modifier.size(48.dp))
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
        if (links.isNotEmpty()) item(key = "tags") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, url) in links) {
                    Surface(onClick = { navigate(JSONObject().put("type", "searchLink").put("source", source).put("url", url)) },
                        shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurface) {
                        Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                            Text(translatedTagName(source, label, "", true, translation.pageOverride, prefs),
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
