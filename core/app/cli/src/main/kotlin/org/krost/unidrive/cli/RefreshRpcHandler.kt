package org.krost.unidrive.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.engine.RemoteEnumeration
import org.krost.unidrive.http.UrlRedaction
import org.krost.unidrive.io.isTrue
import org.krost.unidrive.io.ndjsonString
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.IpcErrorTokens
import org.krost.unidrive.sync.EnumerateResult
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.purgeTombstones
import org.krost.unidrive.sync.resetKeepingPendingReporting
import java.time.Instant
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * IPC verb handler for `refresh.run` (spec §4.2 of unidrive-daemon-design.md).
 *
 * Synchronous reply: `{"ok":true,"job_id":"<uuid>"}` immediately, or
 * `{"ok":false,"error":"busy",...}` if another refresh is in flight.
 *
 * Progress + terminal events are streamed post-reply via the IpcServer's
 * subscriber-set mechanism (sync.subscribe fan-out, mechanism β).
 *
 * `reset: true` without a mount client clears state.db and re-enumerates, keeping the rows that
 * still await upload or whose local copy holds an edit the cloud has not seen
 * ([StateDatabase.resetKeepingPending]); with a mount client it only clears the delta cursor.
 *
 * Invariant I6: at most one refresh.run in flight per daemon. Serialised
 * via [inFlight]; a second concurrent call returns "busy".
 *
 * Terminal event delivery is best-effort per spec §5.2 F9 — if IpcServer
 * close races the emit, the event is dropped silently. Clients (the
 * `unidrive refresh` CLI) treat socket EOF as equivalent to a
 * `refresh.done error=shutdown` event.
 */
class RefreshRpcHandler(
    private val ipcServer: IpcServer,
    private val engine: SyncEngine,
    private val db: StateDatabase,
    private val scope: CoroutineScope,
    // When this returns true a mount client is serving the profile's view from
    // state.db, so refresh must take the one-way enumerate path (no sync_root
    // scan, no deletion guards) instead of the legacy bidirectional reconcile.
    // See docs/dev/specs/mount-view-refresh-design.md §4.
    private val mountClientConnected: () -> Boolean = { false },
    // Whether a hydration upload of the path is queued or in flight (HydrationImpl.hasUploadSlot, late-bound
    // by the daemon wiring). A reset keeps the row of such a path.
    private val uploadInFlight: (path: String) -> Boolean = { false },
    // archive#778: true while the daemon is paused. A refresh enumerates the cloud on either path, so it is refused
    // as `paused` and nothing is reserved.
    private val paused: () -> Boolean = { false },
    // Terminal-event sink. Defaults to the broadcast channel; injectable for tests.
    private val emit: (String) -> Unit = ipcServer::emit,
) {
    private val log = LoggerFactory.getLogger(RefreshRpcHandler::class.java)

    // The enumeration's own rule for "this row's local copy holds an edit the cloud has not seen".
    private val keepGuards =
        RemoteEnumeration.ReapGuards(uploadInFlight = uploadInFlight, cachePathOf = { engine.resolveCachePath(it) })

    private val inFlight = AtomicReference<RefreshJob?>(null)

    data class RefreshJob(val id: String, val job: Job)

    /**
     * Handle one `refresh.run` request. Returns the synchronous reply JSON.
     * If accepted (ok:true), launches the refresh body as a child of [scope].
     */
    fun handle(@Suppress("UNUSED_PARAMETER") connectionId: String, jsonRequest: String): String {
        if (paused()) return """{"ok":false,"error":"paused"}"""
        val jobId = UUID.randomUUID().toString()
        // Reserve the in-flight slot BEFORE launching: a placeholder job is swapped
        // in atomically, so a second concurrent request can never slip through the
        // gap between launch and registration regardless of dispatcher. If another
        // refresh already holds the slot, reject as busy without launching.
        val placeholder = RefreshJob(jobId, Job())
        if (!inFlight.compareAndSet(null, placeholder)) {
            val existing = inFlight.get()
            return ErrorReply(error = IpcErrorTokens.Busy.token, message = "refresh already running (job_id=${existing?.id})").encode()
        }
        // Optional `"reset": true` and `"force_delete": true`. Spec amendment vs.
        // initial §4.2 ("no parameters"): F9 added `reset` to cover the
        // delta-cursor recovery path that was lost when RefreshCommand
        // dropped SyncCommand inheritance in Task 11. Read from the request as JSON:
        // only a top-level boolean counts (see [Flags]); the daemon RPC contract is
        // append-only, so other fields are ignored.
        val (reset, forceDelete) = Flags.of(jsonRequest)
        val mounted = mountClientConnected()
        val launched =
            try {
                scope.launch {
                    val terminalEvent = try {
                        if (mounted) {
                            // Mount-view refresh: one-way remote→state.db. enumerateRemoteIntoState
                            // handles `reset` internally (clears only the cursor — NOT db.resetAll,
                            // which would empty the view if the gather then failed). force_delete is
                            // meaningless here (enumerate cannot delete remote content), so surface
                            // that it was ignored rather than dropping it silently (review gap 5).
                            log.info("refresh.run routed to enumerate (mount client connected): job_id=$jobId reset=$reset")
                            // enumerateRemoteIntoState converts provider failures into EnumerateResult(ok=false)
                            // rather than throwing, so a false result must be surfaced — not emitted as success.
                            // gkrost/unidrive-cli#442: a plain refresh that meets a running pass (which refreshes the view,
                            // but `done` now would come before it has) answers once that pass has ended, with its outcome; the
                            // wait is bounded (RemoteEnumeration.JOIN_MAX_WAIT_MS), then it answers provider_error and frees
                            // the in-flight slot. A reset is not served by another pass: it stays skipped (busy below).
                            val result =
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    if (reset) resetEnumerate(jobId) else engine.enumerateOrJoin(false)
                                }
                            if (result.ok && result.skipped && reset) {
                                // archive#1037: another pass held the single-flight flag, so the cursor reset never ran. A plain
                                // refresh is served by that pass; a reset is not, and "done" would leave an operator who
                                // meant to recover from a poisoned cursor with it.
                                log.info("refresh.run reset skipped: another enumeration is running: job_id=$jobId")
                                """{"event":"refresh.done","job_id":"$jobId","ok":false,"error":"busy","message":$RESET_BUSY_MESSAGE}"""
                            } else if (result.ok) {
                                val forceDeleteIgnored = if (forceDelete) ""","force_delete_ignored":true""" else ""
                                """{"event":"refresh.done","job_id":"$jobId","ok":true$forceDeleteIgnored}"""
                            } else {
                                log.warn("refresh.run enumerate failed: job_id=$jobId error=${result.error}")
                                // Emit a fully-escaped JSON string literal (quotes,
                                // backslashes, control chars, newlines) — not just quote-escaped —
                                // so an exotic provider error message can't produce invalid JSON.
                                val msg = jsonString(result.error?.let(UrlRedaction::redact))
                                """{"event":"refresh.done","job_id":"$jobId","ok":false,"error":"provider_error","message":$msg}"""
                            }
                        } else {
                            // Blocking JDBC and a sync_root scan: off the caller's dispatcher.
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                if (reset) {
                                    // Rows that still await upload, and rows whose local copy holds an edit the cloud has
                                    // not seen, are not part of what a reset rebuilds from the cloud: keep them. A write
                                    // can precede open_write and its upload/error bookkeeping, even on a never-read row.
                                    val report =
                                        db.resetKeepingPendingReporting(rewrite = false) { row ->
                                            keepGuards.holdsUnsyncedEdit(row.path, row)
                                        }
                                    log.info(
                                        "refresh.run reset=true: cleared state.db ({}; the kept rows hold unsynced content) " +
                                            "before re-enumerating: job_id={}",
                                        report.summary(),
                                        jobId,
                                    )
                                }
                                engine.syncOnce(skipTransfers = true, skipRemoteGather = false)
                            }
                            """{"event":"refresh.done","job_id":"$jobId","ok":true}"""
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        log.info("refresh.run cancelled (shutdown): job_id=$jobId")
                        // Subscribers still need closure: emit the terminal event
                        // here, then rethrow so the job ends cancelled instead of
                        // silently completing.
                        runCatching { emit("""{"event":"refresh.done","job_id":"$jobId","ok":false,"error":"shutdown"}""") }
                        throw e
                    } catch (e: Exception) {
                        log.warn("refresh.run failed: job_id=$jobId", e)
                        // See jsonString() — full JSON-string escaping, not quote-only.
                        // The engine's scope/empty-local guards throw IllegalStateException
                        // before any provider call — a client scripting on the token must
                        // not read them as provider failures (archive#532).
                        val token = if (e is IllegalStateException) "engine_guard" else "provider_error"
                        val msg = jsonString(e.message?.let(UrlRedaction::redact))
                        """{"event":"refresh.done","job_id":"$jobId","ok":false,"error":"$token","message":$msg}"""
                    }
                    // Fan terminal event to all sync.subscribe subscribers via the
                    // existing broadcast channel. emit() is non-blocking trySend; the
                    // broadcastJob loop in IpcServer filters by syncSubscribers set.
                    runCatching { emit(terminalEvent) }
                    // Only now is the slot free: a request accepted between the two would have its client read this
                    // refresh's refresh.done as its own (gkrost/unidrive-cli#442).
                    inFlight.set(null)
                }
            } catch (t: Throwable) {
                // launch itself failed (e.g. scope already cancelled): release the
                // reserved slot so the guard can never be left stuck holding the
                // placeholder, then surface the failure to the caller.
                inFlight.compareAndSet(placeholder, null)
                throw t
            }
        // Swap the placeholder for the real job, but only if the launched coroutine
        // hasn't already finished and cleared the slot to null — a CAS avoids
        // resurrecting a stale in-flight entry (which would wrongly reject the next
        // request as busy and make awaitInFlight join a completed job).
        inFlight.compareAndSet(placeholder, RefreshJob(jobId, launched))
        // A job that ends without reaching the line above (cancelled, or failed with an Error) still frees its slot.
        launched.invokeOnCompletion { inFlight.updateAndGet { if (it?.id == jobId) null else it } }
        return """{"ok":true,"job_id":"$jobId"}"""
    }

    // #863: a reset on a mounted profile also drops the tombstones no pending operation names (never an alive row, so the view
    // stays); the pages they freed are rewritten at the next start, not while the mount is served.
    private suspend fun resetEnumerate(jobId: String): EnumerateResult {
        val result = engine.enumerateRemoteIntoState(true)
        // Only a reset that ran drops them: a skipped one (another pass in flight) and a failed one are answered busy / provider_error.
        if (result.ok && !result.skipped) log.info("refresh.run reset=true: purged {} tombstone(s): job_id={}", db.purgeTombstones(Instant.now()), jobId)
        return result
    }

    fun isInFlight(): Boolean = inFlight.get() != null
    fun inFlightJobId(): String? = inFlight.get()?.id

    suspend fun awaitInFlight() {
        inFlight.get()?.job?.join()
    }

    /**
     * The two optional flags of a `refresh.run` request. A flag is set only by a top-level field of that
     * name whose value is the JSON boolean `true`; a field of the same name inside a nested object or array
     * or a string value, a value of another type (the string "true", a number, null) and a body that is not
     * a JSON object all leave it unset.
     */
    internal data class Flags(val reset: Boolean, val forceDelete: Boolean) {
        companion object {
            fun of(jsonRequest: String): Flags {
                val body = jsonRequest.asJsonObjectOrNull() ?: return Flags(reset = false, forceDelete = false)
                return Flags(reset = body.isTrue("reset"), forceDelete = body.isTrue("force_delete"))
            }
        }
    }

    companion object {
        /**
         * Render [s] as a fully-escaped, quote-wrapped JSON string literal for an NDJSON line: [ndjsonString] (quote, backslash,
         * every control character, and NEL / U+2028 / U+2029 so the line cannot be split). A null becomes the empty JSON string
         * `""`. The result already includes the surrounding double-quotes, so call sites interpolate it WITHOUT adding their
         * own (`"message":$msg`).
         */
        internal fun jsonString(s: String?): String = ndjsonString(s ?: "")

        /** The `message` (a JSON string literal) of the `busy` terminal event of a reset that met a running enumeration. */
        internal val RESET_BUSY_MESSAGE: String =
            jsonString("another enumeration is running, so the reset was not applied; try again when it has finished")
    }
}
