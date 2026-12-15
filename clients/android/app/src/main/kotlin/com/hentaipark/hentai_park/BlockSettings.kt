package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.blockRuleError
import uniffi.park_ffi.blockVocabulary

private fun JSONObject.copyObject() = JSONObject(toString())

internal suspend fun ReaderPreferences.blockWorkOrAuthor(source: String, id: String, key: String, name: String) {
    val rules = JSONObject(filterJson)
    val uid = "$source:$id"
    val entries = rules.optJSONObject(key)?.copyObject() ?: JSONObject()
    val patch = JSONObject()
    when (key) {
        "blockedWorks" -> patch.put(key, entries.put(uid,name))
        "blockedAuthors" -> {
            val identity = "$source:${name.trim().lowercase()}"
            val works = entries.optJSONObject(identity)?.optJSONArray("works").strings()
            entries.put(identity, JSONObject().put("name",name).put("works",JSONArray((works + uid).distinct())))
            patch.put(key, entries)
        }
        else -> patch.put(key, JSONArray((rules.optJSONArray(key).strings() + name).distinct()))
    }
    changeBlockRules(patch)
}

@Composable
internal fun DetailBlockActions(prefs: ReaderPreferences, source: String, id: String, detail: JSONObject) {
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Pair<String,String>?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val authors = remember(detail) { detail.filterAuthors() }
    Box {
        TextButton(onClick = { menu = true }) { Text(prefs.tr("内容过滤")) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(prefs.tr("屏蔽作品")) }, onClick = {
                menu = false; pending = "blockedWorks" to detail.optString("title")
            })
            for (author in authors) DropdownMenuItem(text = { Text(prefs.tr("屏蔽作者") + " · " + author) }, onClick = {
                menu = false; pending = "blockedAuthors" to author
            })
        }
    }
    val (key, name) = pending ?: return
    AlertDialog(onDismissRequest = { if (!saving) { pending = null; failed = false } },
        title = { Text(prefs.tr("屏蔽「{label}」", mapOf("label" to name))) },
        text = { if (failed) Text(prefs.tr("保存失败，请重试")) },
        confirmButton = { TextButton(enabled = !saving, onClick = {
            saving = true
            scope.launch {
                try { prefs.blockWorkOrAuthor(source,id,key,name); pending = null }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true }
                finally { saving = false }
            }
        }) { Text(prefs.tr("确定")) } }, dismissButton = {
            TextButton(enabled = !saving,onClick = { pending = null; failed = false }) { Text(prefs.tr("取消")) }
        })
}

@Composable
internal fun BlockSettings(prefs: ReaderPreferences, enabled: Boolean, save: (JSONObject, () -> Unit) -> Unit) {
    val rules = remember(prefs.filterJson) { JSONObject(prefs.filterJson) }
    val vocabulary = remember { JSONObject(blockVocabulary()) }
    val tags = rules.optJSONArray("blockedTags").strings()
    val aliases = rules.optJSONObject("blockedTagAliases") ?: JSONObject()
    fun editTags(next: List<String>, words: JSONObject, done: () -> Unit) {
        save(JSONObject().put("blockedTags", JSONArray(next)).put("blockedTagAliases", words), done)
    }
    SettingsGroup(footer = prefs.tr("* 匹配任意长度，? 匹配一个字符；regex: 使用正则。title: 只匹配标题，分类: 只匹配该分类标签。")) {
        RuleList(prefs, enabled, tags, aliases, vocabulary) { next, words, done -> editTags(next, words, done) }
    }
    for ((key, label) in listOf("blockedWorks" to "已屏蔽作品", "blockedAuthors" to "已屏蔽作者")) {
        val entries = rules.optJSONObject(key) ?: continue
        if (entries.length() == 0) continue
        SettingsGroup(title = prefs.tr(label)) {
            for ((index, id) in entries.keys().withIndex()) {
                if (index > 0) SettingsDivider()
                val name = entries.optJSONObject(id)?.optString("name") ?: entries.optString(id)
                ListItem(headlineContent = { Text(name) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    trailingContent = {
                        TextButton(enabled = enabled, onClick = {
                            save(JSONObject().put(key, entries.copyObject().apply { remove(id) }), {})
                        }) { Text(prefs.tr("取消屏蔽")) }
                    })
            }
        }
    }
    val presets = rules.optJSONObject("blockPresets") ?: JSONObject()
    SettingsGroup(title = prefs.tr("预设屏蔽")) {
        for ((index, preset) in vocabulary.optJSONArray("presets").objects().withIndex()) {
            if (index > 0) SettingsDivider()
            val id = preset.getString("id")
            val config = presets.optJSONObject(id) ?: JSONObject()
            fun update(next: JSONObject, done: () -> Unit = {}) {
                save(JSONObject().put("blockPresets", presets.copyObject().put(id, next)), done)
            }
            var expanded by remember(id) { mutableStateOf(false) }
            ListItem(headlineContent = { Text(prefs.tr(preset.getString("name"))) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                leadingContent = {
                    Icon(painterResource(R.drawable.dropdown_arrow), null,
                        Modifier.size(20.dp).rotate(if (expanded) 180f else 0f))
                },
                trailingContent = { Switch(config.optBoolean("on"), enabled = enabled, onCheckedChange = {
                    update(config.copyObject().put("on", it))
                }) }, modifier = Modifier.clickable { expanded = !expanded })
            if (expanded) {
                for ((setting, label, detail) in listOf(Triple("title", "同时匹配标题", "标题命中任意一项也会被屏蔽"),
                    Triple("strong", "扩大匹配范围", "加入宽泛关键词，可能误屏蔽无关作品"))) {
                    SettingsDivider()
                    PrivacyChoice(prefs.tr(label), prefs.tr(detail), config.optBoolean(setting), enabled) {
                        update(config.copyObject().put(setting,it))
                    }
                }
                var confirmingReset by remember(id) { mutableStateOf(false) }
                Box(Modifier.padding(horizontal = ParkGap.s)) {
                    ParkTool(prefs.tr("恢复默认标签"), R.drawable.restore_order, enabled) { confirmingReset = true }
                }
                if (confirmingReset) {
                    AlertDialog(onDismissRequest = { confirmingReset = false },
                        title = { Text(prefs.tr("恢复默认标签")) },
                        text = { Text(prefs.tr("将替换此组手动修改的标签，是否继续？")) },
                        dismissButton = { TextButton(onClick = { confirmingReset = false }) { Text(prefs.tr("取消")) } },
                        confirmButton = { TextButton(enabled = enabled, onClick = {
                            val defaults = JSONObject()
                            for (flag in listOf("on", "title", "strong")) defaults.put(flag, config.optBoolean(flag))
                            update(defaults) { confirmingReset = false }
                        }) { Text(prefs.tr("确定")) } })
                }
                val strong = (config.optJSONArray("strongEntries") ?: preset.optJSONArray("strongEntries")).strings()
                val ordinary = (config.optJSONArray("entries") ?: preset.optJSONArray("entries")).strings().let {
                    if (config.has("strongEntries")) it else it - strong.toSet()
                }
                for ((key, entries) in listOf("entries" to ordinary, "strongEntries" to strong)) {
                    SettingsDivider()
                    Text(prefs.tr(if (key == "entries") "普通规则" else "扩大范围规则"),
                        Modifier.padding(horizontal = ParkGap.l).padding(top = ParkGap.m),
                        style = MaterialTheme.typography.titleSmall)
                    RuleList(prefs, enabled, entries, config.optJSONObject("aliases") ?: JSONObject(), null,
                        if (key == "entries") strong else ordinary) { next, words, done ->
                        update(config.copyObject().put("strongEntries", JSONArray(strong)).put("entries", JSONArray(ordinary))
                            .put(key, JSONArray(next)).put("aliases", words), done)
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleList(prefs: ReaderPreferences, enabled: Boolean, entries: List<String>, aliases: JSONObject,
    vocabulary: JSONObject?, other: List<String> = emptyList(), change: (List<String>, JSONObject, () -> Unit) -> Unit) {
    var edit by remember { mutableStateOf<String?>(null) }
    fun words(rule: String): List<String> {
        aliases.optJSONArray(rule)?.let { return it.strings() }
        val groups = vocabulary?.optJSONArray("aliases") ?: return emptyList()
        val term = rule.substringAfter(':').trim()
        for (i in 0 until groups.length()) {
            val names = groups.optJSONArray(i).strings()
            if (names.any { it.equals(term, true) }) return names.filterNot { it.equals(term,true) }
        }
        return emptyList()
    }
    Box(Modifier.padding(horizontal = ParkGap.s, vertical = ParkGap.xs)) {
        ParkTool(prefs.tr("添加"), R.drawable.add_action, enabled) { edit = "" }
    }
    for (entry in entries) {
        SettingsDivider()
        ListItem(headlineContent = { Text(entry) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            supportingContent = { Text(prefs.tr("{count} 个多语言别名", mapOf("count" to words(entry).size.toString()))) },
            trailingContent = { TextButton(enabled = enabled, onClick = {
                change(entries - entry, aliases.copyObject().apply { remove(entry) }, {})
            }) { Text(prefs.tr("取消屏蔽")) } }, modifier = Modifier.clickable(enabled) { edit = entry })
    }
    val original = edit ?: return
    var value by remember(original) { mutableStateOf(original) }
    var translations by remember(original) { mutableStateOf(words(original).joinToString("\n")) }
    var error by remember(original) { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = { if (enabled) edit = null }, title = { Text(prefs.tr("编辑屏蔽规则")) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            OutlinedTextField(value, { value = it; error = null }, singleLine = true, enabled = enabled,
                label = { Text(prefs.tr("屏蔽词")) })
            OutlinedTextField(translations, { translations = it; error = null }, enabled = enabled,
                label = { Text(prefs.tr("多语言别名（每行一个）")) })
            error?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(enabled = enabled, onClick = {
        val term = value.trim()
        val names = translations.lines().map(String::trim).filter(String::isNotEmpty).distinctBy { it.lowercase() }
        error = blockRuleError(term) ?: when {
            (entries - original + other).any { it.equals(term,true) } -> "该屏蔽词已存在"
            names.any { it.length > 256 || it.any { c -> c in ":*?" } } -> "多语言别名只能填写普通词语"
            else -> null
        }
        if (error == null) {
            val next = if (original.isEmpty()) entries + term else entries.map { if (it == original) term else it }
            val groups = aliases.copyObject().apply {
                remove(original)
                if (original.isNotEmpty() || names.isNotEmpty()) put(term, JSONArray(names))
            }
            change(next, groups) { edit = null }
        }
    }) { Text(prefs.tr("保存")) } }, dismissButton = {
        TextButton(enabled = enabled, onClick = { edit = null }) { Text(prefs.tr("取消")) }
    })
}
