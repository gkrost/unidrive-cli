package org.krost.unidrive.hydration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.krost.unidrive.io.ndjsonString
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
 * Exactly one `completed` goes out per async read. The engine's own `completed` for the handle (sent before the read returns)
 * is held back at the fan-out ([intercept]), and this one is sent through [Hydration.emitInOrder], so it reaches the fan-out
 * after every event the read sent. One handle id is pending at most once, on any connection; the read's own completed is told
 * by the [AsyncReadTag] its coroutine carries ([StampingEvents]), so an earlier synchronous read's completed of the same id passes through.
 */
internal class AsyncOpenReads(
    private val hydration: Hydration,
    // The fan-out to the subscribers (the stream), past the interception.
    private val fanOut: (HydrationEvent) -> Unit,
) {
    private class Pending(val connectionId: String, val handleId: String, val path: String) {
        @Volatile var job: Job? = null

        // Set by hydration.cancel, by close_read of the handle and by the connection closing; then the outcome is `cancelled`.
        @Volatile var cancelled = false

        @Volatile var connectionClosed = false

        // The engine's own completed for the handle, held back; and the one this class sends in its place.
        var held: HydrationEvent.Completed? = null
        var final: HydrationEvent.Completed? = null
    }

    private val byHandle = ConcurrentHashMap<String, Pending>()

    /** Test seam: called at the named points of the worker and of a cancel ("worker:before-decision", "worker:after-decision", "cancel:before-lock"). */
    @Volatile internal var gate: ((String) -> Unit)? = null

    /** The daemon's scope, set when the handler starts; null (a handler that was never started) refuses async reads. */
    @Volatile var scope: CoroutineScope? = null

    /** Starts the read and answers the request: `queued`, `busy` for a handle id that is pending already, `unsupported` unstarted. */
    fun start(connectionId: String, handleId: String, path: String): String {
        val scope = scope ?: return """{"ok":false,"error":"unsupported"}"""
        val pending = Pending(connectionId, handleId, path)
        if (byHandle.putIfAbsent(handleId, pending) != null) return """{"ok":false,"error":"busy"}"""
        // ATOMIC: the body runs even when a cancel comes first, so every pending read ends with its completed (run reads the flag).
        pending.job = scope.launch(start = CoroutineStart.ATOMIC) { run(pending) }
        return """{"ok":true,"queued":true,"handle_id":${ndjsonString(handleId)},"path":${ndjsonString(path)}}"""
    }

    @Suppress("TooGenericExceptionCaught") // whatever escapes openForRead ends the read as a failure, never the daemon's scope
    private suspend fun run(p: Pending) {
        val result =
            try {
                if (p.cancelled) {
                    OpenResult.Failed(HydrationError.Cancelled)
                } else {
                    // The tag marks every completed this read sends from the engine as this read's own (see [intercept]).
                    withContext(AsyncReadTag(p)) { hydration.openForRead(p.connectionId, p.handleId, p.path) }
                }
            } catch (e: CancellationException) {
                // A daemon stop: no outcome, as for a synchronous read. Otherwise the read was cancelled through this class.
                if (!p.cancelled) {
                    byHandle.remove(p.handleId, p)
                    throw e
                }
                OpenResult.Failed(HydrationError.Cancelled)
            } catch (e: Exception) {
                // openForRead answers its failures; anything else must not reach the daemon's scope.
                OpenResult.Failed(HydrationError.Generic(e.message ?: "open_read failed"))
            }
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
            if (!hydration.emitInOrder(final)) intercept(final)
        }
    }

    /**
     * Called at the fan-out for every event: true when the event was taken here (the engine's own `completed` of a pending
     * read, or this class's own, which is then handed to [fanOut] and ends the read).
     */
    fun intercept(event: HydrationEvent): Boolean {
        if (event !is HydrationEvent.Completed || event.direction != HydrationEvent.Completed.Direction.DOWNLOAD) return false
        val p = byHandle[event.handleId] ?: return false
        // Only a completed this read's own coroutine sent: an earlier synchronous read's of the same handle id passes through.
        if (event.readTag !== p) return false
        synchronized(p) {
            when {
                event === p.final -> byHandle.remove(p.handleId, p)
                p.held == null -> {
                    p.held = event
                    return true
                }
                else -> return false
            }
        }
        fanOut(event)
        return true
    }

    /** hydration.cancel: ends the pending reads of [path] (only that of [handleId] when given). True when one was pending. */
    fun cancel(path: String, handleId: String?): Boolean {
        val targets = byHandle.values.filter { it.path == path && (handleId == null || it.handleId == handleId) }
        return targets.count { cancel(it) } > 0
    }

    /** close_read / close_handle of a handle that is still pending on [connectionId]: the read is cancelled. */
    fun cancelHandle(connectionId: String, handleId: String): Boolean = byHandle[handleId]?.takeIf { it.connectionId == connectionId }?.let { cancel(it) } ?: false

    /** The connection closed: its pending reads end as a synchronous read's wait ends ([Hydration.onConnectionClosed]). */
    fun connectionClosed(connectionId: String) {
        byHandle.values.filter { it.connectionId == connectionId }.forEach {
            it.connectionClosed = true
            cancel(it)
        }
    }

    /** True while [connectionId] has a read pending. */
    fun holds(connectionId: String): Boolean = byHandle.values.any { it.connectionId == connectionId }

    private fun cancel(p: Pending): Boolean {
        gate?.invoke("cancel:before-lock")
        synchronized(p) {
            if (p.final != null) return false
            p.cancelled = true
        }
        p.job?.cancel()
        return true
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
