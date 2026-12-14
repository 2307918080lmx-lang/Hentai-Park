package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.StorageException

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkFavoriteAction(store: ProgressStore, prefs: ReaderPreferences, source: String, id: String,
    summary: JSONObject, favorite: Boolean, catalog: List<JSONObject>, changed: (Boolean) -> Unit,
    navigate: (JSONObject) -> Unit, cancelled: () -> Unit = {}, trigger: @Composable (Boolean, () -> Unit) -> Unit) {
    val scope = rememberCoroutineScope()
    val undo = LocalWorkUndo.current
    var saving by remember {mutableStateOf(false)}
    var saveFailed by remember {mutableStateOf(false)}
    var choosingCategory by rememberSaveable(source,id) { mutableStateOf(false) }
    var similarWork by rememberSaveable(source,id) { mutableStateOf<String?>(null) }
    suspend fun save(categories: List<Long>? = null) {
        val snapshot = summary.toString()
        val change = withContext(Dispatchers.IO) {
            store.changeFavoriteWithUndo(source, snapshot, !favorite, categories)
        }
        undo.favorite(change)
        changed(change.favorite)
    }
    if (choosingCategory) FavoriteCategories(store,prefs,source,id,{choosingCategory=false;cancelled()},"收藏到") { categories ->
        save(categories)
        choosingCategory = false
        saveFailed = false
    }
    fun changeFavorite(checkSimilar: Boolean) {
        val snapshot = summary
        if (saving) return
        saving = true
        scope.launch {
            try {
                val match = if (checkSimilar && !favorite) withContext(Dispatchers.IO) {
                    store.similarFavorite(source, id, snapshot.getString("title"))
                } else null
                when {
                    match != null -> similarWork = JSONObject().put("source",match.source)
                        .put("id",match.id).put("title",match.title).toString()
                    !favorite && prefs.askCategory && withContext(Dispatchers.IO) { store.libraryCategories(null,null).isNotEmpty() } ->
                        choosingCategory = true
                    else -> save()
                }
                saveFailed = false
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: StorageException) { saveFailed = true }
            finally { saving = false }
        }
    }
    similarWork?.let { value ->
        val match = remember(value) { JSONObject(value) }
        val key = match.getString("source")
        val name = catalog.firstOrNull { it.optString("key") == key }?.optString("name")?.takeIf { it.isNotBlank() } ?: key
        AlertDialog(onDismissRequest = { similarWork = null; cancelled() }, title = { Text(prefs.tr("书库中已有相似作品")) },
            text = { Text("「${match.getString("title")}」（$name）") },
            confirmButton = { FlowRow(modifier=Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.End,
                verticalArrangement=Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { similarWork = null; cancelled() }) { Text(prefs.tr("取消")) }
                TextButton(onClick = { similarWork = null; navigate(JSONObject(value).put("type","work")) }) { Text(prefs.tr("打开已有")) }
                Button(onClick = { similarWork = null; changeFavorite(false) }) { Text(prefs.tr("仍然收藏")) }
            } })
    }
    trigger(!saving) { changeFavorite(true) }
    if (saveFailed) Text(prefs.tr("保存失败，请重试"))
}
