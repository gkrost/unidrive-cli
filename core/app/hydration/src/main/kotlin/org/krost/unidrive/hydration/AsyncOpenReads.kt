package org.krost.unidrive.hydration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.krost.unidrive.io.ndjsonString
import java.util.concurrent.ConcurrentHashMap

/**
 * gkrost/unidrive-cli#445 item 7: `hydration.open_read` with `"async":true`. The request is answered at once with
 * `{"ok":true,"queued":true,"handle_id":"...","path":"..."}`; the read runs on the daemon's scope, and its outcome is the
 * `completed` event (direction `download`) of the handle: on success it carries what the synchronous reply carries
 * (`cache_path`, `content_id`, `etag`, `size`, `excluded`), on failure `ok:false` and the token the synchronous reply would
 * answer. A download that fails or a cancel that reaches the download also sends `failed` before it, as a synchronous read does.
 * So one connection carries any number of reads that wait for their bytes.
 *
 * The read runs as the requesting connection's, so everything tied to the connection stays as it is for a synchronous read:
 * the handle is registered on it, `close_read` releases it, and the connection closing ends the wait.
 *
 * Exactly one `completed` goes out per async read. The engine's own `completed` for the read (sent before the read returns,
 * marked in-process with its connection) is held back at the fan-out ([intercept]), and this one is sent through
 * [Hydration.emitInOrder], so it reaches the fan-out after every event the read sent. A read is known by its connection and
 * handle id: another connection's read under the same handle id is never touched. If the fan-out has not seen the outcome
 * [deliveryTimeoutMs] after it was sent (the event collector stalled or is gone), it is handed to the subscribers directly and
 * the read is forgotten, so its handle id and its connection are not held for good.
 */
internal class AsyncOpenReads(
    private val hydration: Hydration,
    private val deliveryTimeoutMs: Long = DELIVERY_TIMEOUT_MS,
    // The fan-out to the subscribers (the stream), past the interception.
    private val fanOut: (HydrationEvent) -> Unit,
) {
    private class Pending(val connectionId: String, val handleId: String, val path: String) {
        val key = keyOf(connectionId, handleId)

        // The read's coroutine, set by the coroutine itself before it reads the cancel flag (see [run]).
        @Volatile var job: Job? = null

        // Set by hydration.cancel, by close_read of the handle and by the connection closing; then the outcome is `cancelled`.
        @Volatile var cancelled = false

        @Volatile var connectionClosed = false

        // The engine's own completed for the read, held back; and the one this class sends in its place (guarded by this).
        var held: HydrationEvent.Completed? = null
        var final: HydrationEvent.Completed? = null
        val delivered = CompletableDeferred<Unit>()
    }

    private val pending = ConcurrentHashMap<String, Pending>()

    // Outcomes handed out directly ([run]'s bound, or a read whose own coroutine was cancelled while it waited) that the
    // collector may still bring to the fan-out: swallowed there by identity, so a read never has two. Bounded by [HANDED_OUT_CAP].
    private val handedOut: MutableSet<HydrationEvent> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    /** The daemon's scope, set when the handler starts; null (a handler that was never started) refuses async reads. */
    @Volatile var scope: CoroutineScope? = null

    /** Starts the read and answers the request: `queued`, `busy` for a read of that handle id pending on the connection, `unsupported` unstarted. */
    fun start(connectionId: String, handleId: String, path: String): String {
        val scope = scope ?: return """{"ok":false,"error":"unsupported"}"""
        val p = Pending(connectionId, handleId, path)
        if (pending.putIfAbsent(p.key, p) != null) return """{"ok":false,"error":"busy"}"""
        // ATOMIC: the body runs even when a cancel comes first, so every pending read ends with its completed (run reads the flag).
        scope.launch(start = CoroutineStart.ATOMIC) { run(p) }
        return """{"ok":true,"queued":true,"handle_id":${ndjsonString(handleId)},"path":${ndjsonString(path)}}"""
    }

    @Suppress("TooGenericExceptionCaught") // whatever escapes openForRead ends the read as a failure, never the daemon's scope
    private suspend fun run(p: Pending) {
        // The job is published before the flag is read, and [cancel] sets the flag before it reads the job (both volatile): a
        // cancel either finds the job, or this read sees the flag and does not start. No window loses it.
        p.job = currentCoroutineContext().job
        val result =
            try {
                if (p.cancelled) OpenResult.Failed(HydrationError.Cancelled) else hydration.openForRead(p.connectionId, p.handleId, p.path)
            } catch (e: CancellationException) {
                // A daemon stop: no outcome, as for a synchronous read. Otherwise the read was cancelled through this class.
                if (!p.cancelled) {
                    pending.remove(p.key, p)
                    throw e
                }
                OpenResult.Failed(HydrationError.Cancelled)
            } catch (e: Exception) {
                // openForRead answers its failures; anything else must not reach the daemon's scope.
                OpenResult.Failed(HydrationError.Generic(e.message ?: "open_read failed"))
            }
        val final =
            withContext(NonCancellable) {
                // A read that got its bytes after it was cancelled keeps no handle; one registered after its connection closed neither.
                if (p.cancelled && result is OpenResult.Ok) hydration.closeReadHandle(p.connectionId, p.handleId)
                if (p.connectionClosed) hydration.onConnectionClosed(p.connectionId)
                val served = (result as? OpenResult.Ok)?.takeUnless { p.cancelled }
                val error = if (served != null) null else (result as? OpenResult.Failed)?.error?.takeUnless { p.cancelled } ?: HydrationError.Cancelled
                HydrationEvent.Completed(p.path, p.handleId, HydrationEvent.Completed.Direction.DOWNLOAD, ok = served != null, error = error, served = served)
                    .also { it.connectionId = p.connectionId }
                    .also { synchronized(p) { p.final = it } }
            }
        var ordered: Boolean? = null
        try {
            // Bounded: a full event buffer whose collector stalled must not hold this coroutine (nor a daemon stop) for good.
            ordered = withContext(NonCancellable) { withTimeoutOrNull(deliveryTimeoutMs) { hydration.emitInOrder(final) } }
            if (ordered == false) intercept(final) else if (ordered == true) withTimeoutOrNull(deliveryTimeoutMs) { p.delivered.await() }
        } finally {
            // Not seen at the fan-out yet (the bound ran out, the daemon stops, or this coroutine was the one a cancel cancelled):
            // hand the outcome out here, forget the read, and swallow the copy the collector may still bring.
            // Marked first: a copy the collector brings between the two steps is swallowed, never sent beside this one.
            if (ordered != false) markHandedOut(final)
            if (pending.remove(p.key, p)) fanOut(final) else synchronized(handedOut) { handedOut.remove(final) }
        }
    }

    /**
     * Called at the fan-out for every event: true when the event was taken here (the engine's own `completed` of a pending
     * read, or this class's own, which is then handed to [fanOut] and ends the read).
     */
    fun intercept(event: HydrationEvent): Boolean {
        if (event !is HydrationEvent.Completed || event.direction != HydrationEvent.Completed.Direction.DOWNLOAD) return false
        if (synchronized(handedOut) { handedOut.remove(event) }) return true
        val connectionId = event.connectionId ?: return false
        val p = pending[keyOf(connectionId, event.handleId)] ?: return false
        synchronized(p) {
            when {
                event === p.final -> if (!pending.remove(p.key, p)) return true // handed out already, by the delivery bound
                p.held == null -> {
                    p.held = event
                    return true
                }
                else -> return false
            }
        }
        fanOut(event)
        p.delivered.complete(Unit)
        return true
    }

    /** hydration.cancel: ends the pending reads of [path] (only those of [handleId] when given). True when one was pending. */
    fun cancel(path: String, handleId: String?): Boolean {
        val targets = pending.values.filter { it.path == path && (handleId == null || it.handleId == handleId) }
        return targets.count { cancel(it) } > 0
    }

    /** close_read / close_handle of a handle that is still pending on [connectionId]: the read is cancelled. */
    fun cancelHandle(connectionId: String, handleId: String): Boolean = pending[keyOf(connectionId, handleId)]?.let { cancel(it) } ?: false

    /** The connection closed: its pending reads end as a synchronous read's wait ends ([Hydration.onConnectionClosed]). */
    fun connectionClosed(connectionId: String) {
        pending.values.filter { it.connectionId == connectionId }.forEach {
            it.connectionClosed = true
            cancel(it)
        }
    }

    /** True while [connectionId] has a read pending. */
    fun holds(connectionId: String): Boolean = pending.values.any { it.connectionId == connectionId }

    private fun markHandedOut(final: HydrationEvent.Completed) =
        synchronized(handedOut) {
            if (handedOut.size >= HANDED_OUT_CAP) handedOut.clear()
            handedOut += final
        }

    private fun cancel(p: Pending): Boolean {
        if (synchronized(p) { p.final != null }) return false
        p.cancelled = true
        p.job?.cancel()
        return true
    }

    companion object {
        /** How long an outcome may take from [Hydration.emitInOrder] to the fan-out before it is handed out directly. */
        const val DELIVERY_TIMEOUT_MS = 30_000L

        private const val HANDED_OUT_CAP = 1024

        private fun keyOf(connectionId: String, handleId: String) = "$connectionId\u0000$handleId"
    }
}
