package org.krost.unidrive.hydration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.QueuedReply
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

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
 * Exactly one `completed` goes out per async read. The read runs under an [AsyncReadTag], so every download completed the
 * engine sends for it carries the read as `readTag` ([StampingEvents]); [intercept] holds those back, and passes a completed
 * of the same handle id that another read sent (an earlier synchronous one, another connection's). The read's own outcome
 * carries the tag too and is sent through [Hydration.emitInOrder], so it reaches the fan-out after every event the read sent.
 * One handle id is pending at most once per connection. If the fan-out has not seen the outcome [deliveryTimeoutMs] after it
 * was sent (the collector stalled or is gone), or the read's own coroutine was cancelled while it waited, the outcome is handed
 * to the subscribers directly and the read is forgotten, so its handle id and its connection are not held; the copy the
 * collector may still bring carries the tag of a read that is no longer pending, and is swallowed.
 */
internal class AsyncOpenReads(
    private val hydration: Hydration,
    private val deliveryTimeoutMs: Long = DELIVERY_TIMEOUT_MS,
    // The fan-out to the subscribers (the stream), past the interception.
    private val fanOut: (HydrationEvent) -> Unit,
) {
    private class Pending(val connectionId: String, val handleId: String, val path: String, val stream: Boolean) {
        val key = keyOf(connectionId, handleId)

        // The read's coroutine, published by the coroutine itself before it reads the cancel flag (see [run]).
        @Volatile var job: Job? = null

        // Set by hydration.cancel, by close_read of the handle and by the connection closing; then the outcome is `cancelled`.
        @Volatile var cancelled = false

        @Volatile var connectionClosed = false

        // The completed this class sends in place of the engine's own, which [intercept] swallows (guarded by this).
        var final: HydrationEvent.Completed? = null
        val delivered = CompletableDeferred<Unit>()
    }

    private val pending = ConcurrentHashMap<String, Pending>()

    /** Test seam: called at the named points of the worker and of a cancel ("worker:before-decision", "worker:after-decision", "cancel:before-lock"). */
    @Volatile internal var gate: ((String) -> Unit)? = null

    /** The daemon's scope, set when the handler starts; null (a handler that was never started) refuses async reads. */
    @Volatile var scope: CoroutineScope? = null

    /** Starts the read and answers the request: `queued`, `busy` for a read of that handle id pending on the connection, `unsupported` unstarted. */
    @OptIn(DelicateCoroutinesApi::class) // CoroutineStart.ATOMIC, as HydrationImpl does
    fun start(connectionId: String, handleId: String, path: String, stream: Boolean = false): String {
        val scope = scope ?: return ErrorReply(error = "unsupported").encode()
        val p = Pending(connectionId, handleId, path, stream)
        if (pending.putIfAbsent(p.key, p) != null) return ErrorReply(error = "busy").encode()
        // ATOMIC: the body runs even when a cancel comes first, so every pending read ends with its completed (run reads the flag).
        scope.launch(start = CoroutineStart.ATOMIC) { run(p) }
        return QueuedReply(handleId = handleId, path = path).encode()
    }

    @Suppress("TooGenericExceptionCaught") // whatever escapes openForRead ends the read as a failure, never the daemon's scope
    private suspend fun run(p: Pending) {
        // The job is published before the flag is read, and [cancel] sets the flag before it reads the job (both volatile): a
        // cancel either finds the job, or this read sees the flag and does not start. No window loses it.
        p.job = currentCoroutineContext().job
        val result =
            try {
                if (p.cancelled) {
                    OpenResult.Failed(HydrationError.Cancelled)
                } else {
                    // The tag marks every completed this read sends from the engine as this read's own (see [intercept]).
                    withContext(AsyncReadTag(p) + (if (p.stream) StreamedRead() else EmptyCoroutineContext)) { hydration.openForRead(p.connectionId, p.handleId, p.path) }
                }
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
                gate?.invoke("worker:before-decision")
                // ONE terminal transition: a cancel and this completion compete for it under p's lock. If the cancel got there first
                // the read ends cancelled and a handle it opened is closed; if this did, a cancel answers false from then on.
                var closeHandle = false
                val final =
                    synchronized(p) {
                        val cancelled = p.cancelled
                        closeHandle = cancelled && result is OpenResult.Ok
                        val served = (result as? OpenResult.Ok)?.takeUnless { cancelled }
                        val error = if (served != null) null else (result as? OpenResult.Failed)?.error?.takeUnless { cancelled } ?: HydrationError.Cancelled
                        HydrationEvent.Completed(p.path, p.handleId, HydrationEvent.Completed.Direction.DOWNLOAD, ok = served != null, error = error, served = served, readTag = p)
                            .also { p.final = it }
                    }
                // A read that got its bytes after it was cancelled keeps no handle; one registered after its connection closed neither.
                if (closeHandle) hydration.closeReadHandle(p.connectionId, p.handleId)
                if (p.connectionClosed) hydration.onConnectionClosed(p.connectionId)
                gate?.invoke("worker:after-decision")
                final
            }
        try {
            // Bounded: a full event buffer whose collector stalled must not hold this coroutine (nor a daemon stop) for good.
            val ordered = withContext(NonCancellable) { withTimeoutOrNull(deliveryTimeoutMs) { hydration.emitInOrder(final) } }
            if (ordered == false) {
                intercept(final)
            } else if (ordered == true) {
                // A client cancel cancels this coroutine; the outcome still goes out in the flow's order (after the read's `failed`
                // and progress), so the wait for the collector is not cancellable then, only bounded. A daemon stop (not
                // [Pending.cancelled]) keeps the immediate hand-out of the finally below.
                val awaitDelivery: suspend () -> Unit = { withTimeoutOrNull(deliveryTimeoutMs) { p.delivered.await() } }
                if (p.cancelled) withContext(NonCancellable) { awaitDelivery() } else awaitDelivery()
            }
        } finally {
            // Not seen at the fan-out yet (the bound ran out, the daemon stops, or this coroutine was the one a cancel cancelled):
            // hand the outcome out here and forget the read; [intercept] swallows the copy the collector may still bring.
            if (pending.remove(p.key, p)) fanOut(final)
        }
    }

    /**
     * Called at the fan-out for every event: true when the event was taken here. A download completed tagged by a read is that
     * read's: the engine's own is held back, the read's outcome is handed to [fanOut] once, while the read is still pending.
     */
    fun intercept(event: HydrationEvent): Boolean {
        if (event !is HydrationEvent.Completed || event.direction != HydrationEvent.Completed.Direction.DOWNLOAD) return false
        // Only a completed an async read's own coroutine sent: another read's of the same handle id passes through.
        val p = event.readTag as? Pending ?: return false
        synchronized(p) {
            if (event !== p.final) return true // the engine's own completed of the read: swallowed, the read's outcome replaces it
            if (!pending.remove(p.key, p)) return true // handed out already, by [run]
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

    private fun cancel(p: Pending): Boolean {
        gate?.invoke("cancel:before-lock")
        synchronized(p) {
            if (p.final != null) return false
            p.cancelled = true
        }
        p.job?.cancel()
        return true
    }

    companion object {
        /** How long an outcome may take from [Hydration.emitInOrder] to the fan-out before it is handed out directly. */
        const val DELIVERY_TIMEOUT_MS = 30_000L

        private fun keyOf(connectionId: String, handleId: String) = "$connectionId\u0000$handleId"
    }
}

/** The coroutine-context mark of an async read; [StampingEvents] copies [owner] onto the download completed the read sends. */
internal class AsyncReadTag(val owner: Any) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AsyncReadTag>
}

/** The event bus of [HydrationImpl]: a download completed sent under an [AsyncReadTag] carries it as `readTag`. */
internal class StampingEvents {
    val flow = MutableSharedFlow<HydrationEvent>(extraBufferCapacity = 64)

    suspend fun emit(event: HydrationEvent) = flow.emit(stamp(event))

    fun tryEmit(event: HydrationEvent): Boolean = flow.tryEmit(event)

    private suspend fun stamp(event: HydrationEvent): HydrationEvent {
        if (event !is HydrationEvent.Completed || event.readTag != null || event.direction != HydrationEvent.Completed.Direction.DOWNLOAD) return event
        val tag = coroutineContext[AsyncReadTag] ?: return event
        return event.copy(readTag = tag.owner)
    }
}

/**
 * The refusal of the flags of an `open_read` request, or null: `async` that is not a boolean (`invalid_async`, #445 item 7), and
 * `stream` (#1407, `hydration.open_read_stream`) that is not a boolean or is true without `"async":true` (`invalid_stream`: a
 * synchronous reply has no early event to carry the staging file with).
 */
internal fun HydrationRequest.openReadFlagError(): String? =
    when {
        has("async") && bool("async") == null -> "invalid_async"
        has("stream") && (bool("stream") == null || (bool("stream") == true && bool("async") != true)) -> "invalid_stream"
        else -> null
    }
