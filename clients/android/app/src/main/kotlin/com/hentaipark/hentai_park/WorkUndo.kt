package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.FavoriteUndo
import uniffi.park_ffi.ProgressStore

internal val LocalWorkUndo = staticCompositionLocalOf<WorkUndo> { error("Missing WorkUndoHost") }

@Composable
internal fun workUndoRevision(): Int = LocalWorkUndo.current.revision

@Composable
internal fun WorkUndoHost(store: ProgressStore, prefs: ReaderPreferences, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val undo = remember(store, prefs, prefs.incognito) { WorkUndo(store, prefs, scope) }
    DisposableEffect(undo) { onDispose { undo.notices.currentSnackbarData?.dismiss() } }
    CompositionLocalProvider(LocalWorkUndo provides undo) {
        Box(Modifier.fillMaxSize()) {
            content()
            SnackbarHost(undo.notices, Modifier.align(Alignment.BottomCenter).imePadding()
                .navigationBarsPadding().widthIn(max = 560.dp).padding(horizontal = 16.dp, vertical = 12.dp))
        }
    }
}

/** 操作菜单关闭后短时保留最近一次可撤销的本地修改，不写入系统状态。 */
internal class WorkUndo(
    private val store: ProgressStore,
    private val prefs: ReaderPreferences,
    private val scope: CoroutineScope,
) {
    val notices = SnackbarHostState()
    var revision by mutableIntStateOf(0)
        private set

    private fun offer(message: String, restore: suspend () -> Boolean) {
        notices.currentSnackbarData?.dismiss()
        scope.launch {
            val result = notices.showSnackbar(prefs.tr(message), prefs.tr("撤销"), duration = SnackbarDuration.Short)
            if (result != SnackbarResult.ActionPerformed) return@launch
            val restored = try {
                restore()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                false
            }
            if (restored) revision++
            else notices.showSnackbar(prefs.tr("保存失败，请重试"))
        }
    }

    fun favorite(change: FavoriteUndo) {
        if (change.wasFavorite == change.favorite) return
        offer(if (change.favorite) "已收藏" else "已取消收藏") {
            withContext(Dispatchers.IO) { store.undoFavorite(change) }
        }
    }

    suspend fun block(source: String, id: String, key: String, name: String) {
        val author = key == "blockedAuthors"
        val identity = if (author) "$source:${name.trim().lowercase()}" else "$source:$id"
        val previous = JSONObject(prefs.filterJson).optJSONObject(key)?.opt(identity)
        prefs.blockWorkOrAuthor(source, id, key, name)
        val written = JSONObject(prefs.filterJson).getJSONObject(key).get(identity).toString()
        if (previous?.toString() == written) return
        offer(if (author) "已屏蔽作者" else "已屏蔽作品") {
            // 只回滚这一项。作者条目可能已有其他作品，不能直接删除整条规则。
            val entries = JSONObject(prefs.filterJson).optJSONObject(key) ?: return@offer false
            if (entries.opt(identity)?.toString() != written) return@offer false
            if (previous == null) entries.remove(identity) else entries.put(identity, previous)
            prefs.changeBlockRules(JSONObject().put(key, entries))
            true
        }
    }
}
