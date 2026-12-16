package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import org.json.JSONObject

internal fun JSONObject.onlyPreviews(): Boolean {
    if (opt("previewOnly") == true) return true
    val media = optJSONArray("media").objects()
    return media.isNotEmpty() && media.all { it.opt("previewOnly") == true }
}

@Composable
internal fun SearchVisibilityOptions(
    prefs: ReaderPreferences, showBlocked: Boolean, hidePreviews: Boolean,
    blocked: (Boolean) -> Unit, previews: ((Boolean) -> Unit)? = null
) {
    var open by remember { mutableStateOf(false) }
    Box {
        ParkMenuChip(
            label = prefs.tr("内容过滤"),
            active = showBlocked || hidePreviews,
            onClick = { open = true },
        )
        DropdownMenu(expanded=open,onDismissRequest={ open=false }) {
            DropdownMenuItem(text={ Text(prefs.tr(if (showBlocked) "隐藏被过滤内容" else "显示被过滤内容")) },
                onClick={ blocked(!showBlocked);open=false })
            if (previews != null) DropdownMenuItem(text={ Text(prefs.tr(if (hidePreviews) "显示预览内容" else "隐藏预览内容")) },
                onClick={ previews(!hidePreviews);open=false })
        }
    }
}

// A new installation has no saved domainOrder. Always merge it with the
// contract defaults before rendering choices or deriving search targets.
internal fun searchScopeDomains(order: List<String>, dimension: String, media: String): List<String> {
    val exact = when (media) {
        "game" -> setOf("onlineGame", "game")
        "novel", "tavern" -> setOf(media)
        else -> null
    }
    val domains = uniffi.park_ffi.discoveryDomains(order, dimension, if (exact == null) media else "all")
    return if (exact == null) domains else domains.filter { it in exact }
}

@Composable
private fun SearchScopeChoice(
    selected: String, default: String, options: Map<String, String>, title: String, change: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        ParkMenuChip(
            label = if (selected == default) title else options[selected] ?: title,
            active = selected != default,
            onClick = { open = true },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((key, label) in options) {
                DropdownMenuItem(
                    text = { Text(label) },
                    trailingIcon = if (key == selected) {
                        { Icon(androidx.compose.ui.res.painterResource(R.drawable.check_action), null) }
                    } else null,
                    onClick = { open = false; change(key) },
                )
            }
        }
    }
}

@Composable
internal fun SearchDomainChoice(
    prefs: ReaderPreferences, domain: String, domains: List<String>, change: (String) -> Unit,
) {
    val labels = remember(prefs, domains) {
        buildMap {
            put("", prefs.tr("全部分类"))
            for (key in domains) domainNames[key]?.let { put(key, prefs.tr(it)) }
        }
    }
    SearchScopeChoice(domain, "", labels, prefs.tr("全部分类"), change)
}

@Composable
internal fun SearchMediaChoice(prefs: ReaderPreferences, media: String, change: (String) -> Unit) {
    val labels = remember(prefs) {
        linkedMapOf(
            "all" to prefs.tr("全部"), "image" to prefs.tr("图片"), "video" to prefs.tr("视频"),
            "voice" to (prefs.tr("音频") + " / " + prefs.tr("音声")),
            "game" to prefs.tr("游戏"), "novel" to prefs.tr("小说"),
            "tavern" to prefs.tr("酒馆"), "other" to prefs.tr("其他"),
        )
    }
    SearchScopeChoice(media, "all", labels, prefs.tr("媒体类型"), change)
}

@Composable
internal fun SearchDimensionChoice(prefs: ReaderPreferences, dimension: String, change: (String) -> Unit) {
    val labels = remember(prefs) { dimensionLabels.mapValues { prefs.tr(it.value) } }
    SearchScopeChoice(dimension, "all", labels, prefs.tr("内容范围"), change)
}
