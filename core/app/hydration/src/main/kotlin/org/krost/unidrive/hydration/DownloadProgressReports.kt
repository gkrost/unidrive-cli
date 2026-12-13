package org.krost.unidrive.hydration

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/**
 * gkrost/unidrive-cli#23: while [wait] runs, a `downloading` event every [intervalMs] in which a download of [path] runs, for
 * this request ([handleId] of an open_read, null for a hydrate). tryEmit: progress never holds up a read. The bytes reported
 * are the most this request has seen: a provider that retries opens its staging file anew (TRUNCATE_EXISTING), and the
 * progress of one request never goes back.
 *
 * A streamed read ([StreamedRead] in the context, #1407) also runs [watchStreamedRead] beside the wait; when that ends the read
 * with [StreamRestartedException] the wait is cancelled and the exception is thrown from here.
 */
internal suspend fun <T> reportingDownloadProgress(
    mount: MountEngine,
    events: StampingEvents,
    intervalMs: Long,
    path: String,
    handleId: String?,
    wait: suspend () -> T,
): T {
    val streamed = handleId?.let { h -> coroutineContext[StreamedRead]?.let { h to it } }
    if (intervalMs <= 0 && streamed == null) return wait()
    return coroutineScope {
        val ticker =
            launch {
                var bytesDone = 0L
                while (intervalMs > 0) {
                    delay(intervalMs)
                    mount.downloadProgress(path)?.let {
                        bytesDone = maxOf(bytesDone, it.bytesDone)
                        events.tryEmit(HydrationEvent.Downloading(path, handleId, bytesDone, it.bytesTotal))
                    }
                }
            }
        val streamer = streamed?.let { (h, read) -> launch { watchStreamedRead(path, h, mount::stagingOf, { p -> mount.downloadProgress(p)?.bytesTotal ?: 0L }, events::tryEmit, read = read) } }
        try {
            wait()
        } finally {
            ticker.cancel()
            streamer?.cancel()
        }
    }
}
