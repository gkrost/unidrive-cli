@file:OptIn(ExperimentalSerializationApi::class)

package org.krost.unidrive.ipc

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Written ahead of the next line of a subscriber whose queue overflowed: [sinceLast] lines were dropped (`hydration.subscribe`, `sync.subscribe`). */
@Serializable
data class LostEvent(
    @EncodeDefault val event: String = "lost",
    @SerialName("since_last") val sinceLast: Long,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** The same sentinel on the history stream. */
@Serializable
data class HistoryLostEvent(
    @EncodeDefault val event: String = "history.lost",
    @SerialName("since_last") val sinceLast: Long,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** One row of the history stream; [row] holds the members of a `history.list` row. */
@Serializable
data class HistoryRowEvent(
    @EncodeDefault val event: String = "history.row",
    val seq: Long,
    val row: JsonObject,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/**
 * The end of a `refresh.run` job: [error] is absent on success, else `busy`, `provider_error`, `engine_guard` or `shutdown`
 * (no [message] for `shutdown`). [forceDeleteIgnored] is set where a mount's refresh had no deletion to force.
 */
@Serializable
data class RefreshDoneEvent(
    @EncodeDefault val event: String = "refresh.done",
    @SerialName("job_id") val jobId: String,
    val ok: Boolean,
    val error: String? = null,
    val message: String? = null,
    @SerialName("force_delete_ignored") val forceDeleteIgnored: Boolean = false,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/**
 * The end of a `sync.enumerate` job: on success [upserted], [reaped] and [complete] and no [error]; else [error] is `busy`,
 * `provider_error` or `shutdown` (no [message] for `shutdown`) and the counts are absent.
 */
@Serializable
data class EnumerateDoneEvent(
    @EncodeDefault val event: String = "enumerate.done",
    @SerialName("job_id") val jobId: String,
    val ok: Boolean,
    val error: String? = null,
    val message: String? = null,
    val upserted: Int? = null,
    val reaped: Int? = null,
    val complete: Boolean? = null,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** What a new `sync.subscribe` subscriber is told of a sync that is already running: one line per fact the server holds. */
sealed interface SyncStateEvent : IpcLine

@Serializable
data class SyncStartedEvent(
    @EncodeDefault val event: String = "sync_started",
    val profile: String,
    val timestamp: String,
) : SyncStateEvent {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

@Serializable
data class ScanProgressEvent(
    @EncodeDefault val event: String = "scan_progress",
    val profile: String,
    val phase: String,
    val count: Int,
    val timestamp: String,
) : SyncStateEvent {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

@Serializable
data class ActionCountEvent(
    @EncodeDefault val event: String = "action_count",
    val profile: String,
    val total: Int,
    val timestamp: String,
) : SyncStateEvent {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

@Serializable
data class ActionProgressEvent(
    @EncodeDefault val event: String = "action_progress",
    val profile: String,
    val index: Int,
    val total: Int,
    val action: String,
    val path: String,
    val timestamp: String,
) : SyncStateEvent {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}
