package org.krost.unidrive.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.engine.RemoteShrinkTripped
import org.krost.unidrive.http.UrlRedaction
import java.time.Instant

@Suppress("TooManyFunctions") // one onSafeguard overload per typed guard (#267); each emits its own token and fields, none hides another
class IpcProgressReporter(
    private val server: IpcServer,
    private val profileName: String,
) : ProgressReporter {
    // gkrost/unidrive-cli#1333: [state], when given, steps the state the server holds with the line in one step under the
    // stream's lock, so a new subscriber's dump and the lines it is handed after it neither miss nor repeat this one, and
    // no change another thread made between reading and writing is lost.
    private fun emit(
        event: String,
        state: ((IpcServer.SyncState?) -> IpcServer.SyncState)? = null,
        block: JsonObjectBuilder.() -> Unit,
    ) {
        val json =
            buildJsonObject {
                put("event", event)
                put("profile", profileName)
                block()
                put("timestamp", Instant.now().toString())
            }
        server.emit(json.toString(), state)
    }

    // Turns a step over the state the server holds into one that starts from the reporter's own fresh state where none is.
    private fun step(change: (IpcServer.SyncState) -> IpcServer.SyncState): (IpcServer.SyncState?) -> IpcServer.SyncState =
        { current -> change(current ?: IpcServer.SyncState(profile = profileName)) }

    fun emitSyncStarted() {
        emit("sync_started", step { IpcServer.SyncState(profile = profileName) }) {}
    }

    fun emitSyncError(message: String) {
        val sanitized = UrlRedaction.redact(message).replace("\n", " ").take(500)
        emit("sync_error") {
            put("message", sanitized)
        }
    }

    fun emitPollState(
        state: String,
        intervalSeconds: Int,
        idleCycles: Int,
    ) {
        emit("poll_state") {
            put("state", state)
            put("interval_s", intervalSeconds)
            put("idle_cycles", idleCycles)
        }
    }

    override fun onScanProgress(
        phase: String,
        count: Int,
    ) {
        emit("scan_progress", step { it.copy(phase = phase, scanCount = count) }) {
            put("phase", phase)
            put("count", count)
        }
    }

    override fun onReconcileProgress(
        processed: Int,
        total: Int,
    ) {
        // UD-240g: reconcile-phase heartbeat. UI clients can render a progress
        // bar from (processed / total) and stop showing "stuck on local scan".
        emit("reconcile_progress", step { it.copy(phase = "reconcile", scanCount = processed) }) {
            put("processed", processed)
            put("total", total)
        }
    }

    override fun onActionCount(
        total: Int,
        preFilterTotal: Int,
        filterReason: String?,
    ) {
        emit("action_count", step { it.copy(actionTotal = total) }) {
            put("total", total)
            // UD-201: surface the pre-filter total and drop reason so IPC
            // clients (tray, `unidrive status`) can render the divergence
            // case symmetrically with the CLI summary.
            if (preFilterTotal != total) {
                put("pre_filter_total", preFilterTotal)
                if (filterReason != null) put("filter_reason", filterReason)
            }
        }
    }

    override fun onActionProgress(
        index: Int,
        total: Int,
        action: String,
        path: String,
    ) {
        emit("action_progress", step { it.copy(actionIndex = index, actionTotal = total, lastAction = action, lastPath = path) }) {
            put("index", index)
            put("total", total)
            put("action", action)
            put("path", path)
        }
    }

    override fun onTransferProgress(
        path: String,
        bytesTransferred: Long,
        totalBytes: Long,
    ) {
        emit("transfer_progress") {
            put("path", path)
            put("bytes_transferred", bytesTransferred)
            put("total_bytes", totalBytes)
        }
    }

    override fun onSyncComplete(
        downloaded: Int,
        uploaded: Int,
        conflicts: Int,
        durationMs: Long,
        actionCounts: Map<String, Int>,
        failed: Int,
    ) {
        emit("sync_complete", step { it.copy(isComplete = true, downloaded = downloaded, uploaded = uploaded, conflicts = conflicts, durationMs = durationMs) }) {
            put("downloaded", downloaded)
            put("uploaded", uploaded)
            put("conflicts", conflicts)
            put("duration_ms", durationMs)
        }
    }

    override fun onWarning(message: String) {
        val sanitized = UrlRedaction.redact(message).replace("\n", " ").take(500)
        emit("warning") {
            put("message", sanitized)
        }
    }

    /**
     * gkrost/unidrive-cli#267: the same `warning` event and message as before (a client that shows text is unchanged),
     * plus the stable `token` and the trip's numbers, so a client can tell a safeguard from any other warning and offer
     * the decision in its own words. Additive: no field an older client reads changes.
     */
    override fun onSafeguard(
        trip: SafeguardTripped,
        deferred: Boolean,
    ) {
        val sanitized = UrlRedaction.redact(SafeguardText.warning(trip, deferred)).replace("\n", " ").take(500)
        emit("warning") {
            put("message", sanitized)
            put("token", SafeguardTripped.TOKEN)
            put(
                "safeguard",
                buildJsonObject {
                    put("kind", trip.kind.token)
                    put("planned", trip.planned)
                    trip.total?.let { put("total", it) }
                    put("threshold", trip.threshold)
                    trip.subtree?.let { put("subtree", it) }
                    put("deferred", deferred)
                },
            )
        }
    }

    /** gkrost/unidrive-cli#267: the `warning` event with the engine's neutral message, a stable `token` and the trip's numbers. */
    override fun onSafeguard(trip: RemoteShrinkTripped) {
        emit("warning") {
            put("message", UrlRedaction.redact(trip.message).replace("\n", " ").take(500))
            put("token", RemoteShrinkTripped.TOKEN)
            put(
                "guard",
                buildJsonObject {
                    put("observed_alive", trip.observedAlive)
                    put("baseline", trip.baseline)
                    put("min_percent", trip.minPercent)
                },
            )
        }
    }

    override fun onSafeguard(trip: SyncRootChangedTripped) {
        emit("warning") {
            put("message", UrlRedaction.redact(trip.message).replace("\n", " ").take(500))
            put("token", SyncRootChangedTripped.TOKEN)
            put(
                "guard",
                buildJsonObject {
                    put("stored_root", trip.storedRoot)
                    put("current_root", trip.currentRoot)
                },
            )
        }
    }

    override fun onSafeguard(trip: ScopeGuardTripped) {
        emit("warning") {
            put("message", UrlRedaction.redact(trip.message).replace("\n", " ").take(500))
            put("token", ScopeGuardTripped.TOKEN)
            put(
                "guard",
                buildJsonObject {
                    put("persisted_scope", JsonArray(trip.persistedScope.map { JsonPrimitive(it) }))
                },
            )
        }
    }

    override fun onSafeguard(trip: EmptySyncRootTripped) {
        emit("warning") {
            put("message", UrlRedaction.redact(trip.message).replace("\n", " ").take(500))
            put("token", EmptySyncRootTripped.TOKEN)
            put(
                "guard",
                buildJsonObject {
                    put("hydrated", trip.hydrated)
                    put("total", trip.total)
                },
            )
        }
    }
}
