package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import uniffi.park_ffi.discoveryDomains

@Composable
internal fun BatchSites(prefs: ReaderPreferences, sites: List<JSONObject>, leave: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    var selected by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var removed by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val available = sites.filterNot { it.getString("key") in removed }
    val chosen = available.filter { it.getString("key") in selected }
    val personal = chosen.filter { it.optString("origin", "builtin") !in listOf("builtin", "official") }
    var categories by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val editable = !saving && chosen.isNotEmpty()
    fun applyEdit(action: String, category: String? = null) {
        if (!editable) return
        saving = true
        failed = false
        scope.launch {
            try {
                if (action == "remove") {
                    for (site in personal) {
                        sourceCall(context, prefs.proxy) { service, request ->
                            service.previewInstalledPlugin(site.toString(), "uninstall", null, version, request).use {
                                service.applyPluginChange(context, it, request)
                            }
                        }
                        removed = removed + site.getString("key")
                        prefs.displayOrder.clear()
                    }
                } else {
                    sourceCall(context, prefs.proxy) { service, request ->
                        val sources = chosen.map { it.getString("key") }
                        service.editPlugins(sources, action, category, request)
                        sources.forEach { HomeSnapshots.invalidate(context, it) }
                    }
                    prefs.displayOrder.clear()
                }
                leave()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { saving = false }
        }
    }
    BackHandler { if (!saving) leave() }
    val all = available.isNotEmpty() && chosen.size == available.size
    val title = prefs.copy.text("已选择 {value0} 项", mapOf("value0" to chosen.size.toString()))
    SettingsLayout(prefs, title, leave, backEnabled = !saving, actions = {
        ParkTool(prefs.tr(if (all) "取消全选" else "全选"), R.drawable.select_action, !saving) {
            selected = if (all) emptyList() else available.map { it.getString("key") }
        }
    }) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ParkTool(prefs.tr("启用"), enabled = editable) { applyEdit("enable") }
            ParkTool(prefs.tr("停用"), enabled = editable) { applyEdit("disable") }
            ParkTool(prefs.tr("置顶"), enabled = editable) { applyEdit("first") }
            ParkTool(prefs.tr("置底"), enabled = editable) { applyEdit("last") }
            Box {
                ParkTool(prefs.tr("选择分类"), R.drawable.category_action, editable) { categories = true }
                DropdownMenu(expanded = categories, onDismissRequest = { categories = false }) {
                    DropdownMenuItem(text = { Text(prefs.tr("默认")) }, onClick = { categories = false; applyEdit("category") })
                    for (key in discoveryDomains(prefs.domainOrder, "all", "all")) {
                        DropdownMenuItem(text = { Text(prefs.tr(domainNames[key] ?: key)) },
                            onClick = { categories = false; applyEdit("category", key) })
                    }
                }
            }
            TextButton(enabled = !saving && personal.isNotEmpty(), onClick = { confirm = true }) {
                Text(prefs.tr("卸载"), color = if (personal.isEmpty()) LocalContentColor.current else MaterialTheme.colorScheme.error)
            }
        }
        if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) Text(prefs.tr("保存失败，请重试"), color = MaterialTheme.colorScheme.error)
        LazyColumn {
            items(available, key = { it.getString("key") }) { site ->
                val key = site.getString("key")
                val checked = key in selected
                ListItem(headlineContent = { Text(key) }, supportingContent = {
                    Text(prefs.tr(if (site.optBoolean("enabled", true)) "启用" else "已停用"))
                }, leadingContent = { Checkbox(checked, null, enabled = !saving) },
                    modifier = Modifier.toggleable(checked, !saving, Role.Checkbox) {
                        selected = if (it) selected + key else selected - key
                    })
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(prefs.tr("卸载所选第三方站点？")) },
        text = { Text(personal.joinToString("\n") { it.getString("key") }, Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(prefs.tr("取消")) } },
        confirmButton = { TextButton(onClick = { confirm = false; applyEdit("remove") }) { Text(prefs.tr("卸载")) } })
}
