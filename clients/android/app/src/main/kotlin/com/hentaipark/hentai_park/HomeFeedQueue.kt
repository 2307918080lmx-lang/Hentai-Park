package com.hentaipark.hentai_park

import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.park_ffi.SourceFailure

internal object HomeFeedQueue {
    // Match the shared browser pool. Acquire before creating a native request and
    // release before backoff or user interaction, including on cancellation.
    private val slots = Semaphore(3)
    private val backoffMs = longArrayOf(1_500L, 4_000L)

    suspend fun run(canRetry: () -> Boolean, read: suspend () -> Unit) {
        var retries = 0
        var readMs = 0L
        while (true) {
            try {
                slots.withPermit {
                    currentCoroutineContext().ensureActive()
                    val start = SystemClock.elapsedRealtime()
                    try {
                        // The native feed call has 45s. Leave room for setup, independent of queue time.
                        withTimeoutOrNull(50_000L) { read() } ?: throw SourceFailure.Timeout()
                    } finally {
                        readMs += SystemClock.elapsedRealtime() - start
                    }
                }
                return
            } catch (failure: SourceFailure) {
                currentCoroutineContext().ensureActive()
                // Don't start a third long read after two full timeouts.
                if (readMs >= 50_000L || retries == backoffMs.size || !canRetry()) throw failure
                delay(backoffMs[retries++])
            }
        }
    }
}
