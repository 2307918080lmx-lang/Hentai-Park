package com.hentaipark.hentai_park

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Main-thread state. Commit only the requested membership, not a stale copy of the entire set. */
internal class HomeSectionSelection(
    initial: Set<String>,
    private val persist: suspend (String, Boolean) -> Unit,
) {
    var selected by mutableStateOf(initial)
        private set
    private val committed = initial.toMutableSet()
    private val pending = mutableMapOf<String, Any>()
    private val writes = Mutex()

    suspend fun toggle(id: String) {
        val enable = id !in selected
        selected = if (enable) selected + id else selected - id
        val ticket = Any()
        pending[id] = ticket
        // A shelf can leave composition immediately after a tap. Finish the short
        // preference write even then, without tying any network work to it.
        withContext(NonCancellable) {
            writes.withLock {
                if (pending[id] !== ticket) return@withLock
                try {
                    if ((id in committed) != enable) {
                        persist(id, enable)
                        if (enable) committed.add(id) else committed.remove(id)
                    }
                } catch (e: Exception) {
                    if (pending[id] === ticket) {
                        selected = if (id in committed) selected + id else selected - id
                        throw e
                    }
                } finally {
                    if (pending[id] === ticket) pending.remove(id)
                }
            }
        }
    }
}
