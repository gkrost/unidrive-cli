@file:OptIn(ExperimentalSerializationApi::class)

package org.krost.unidrive.ipc

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * One transfer row of `history.list` (and of the `history.row` event). An unmeasured value is `null` and written, never 0;
 * the members a host report brings ([source] to [firstPaths]) are omitted on an engine row.
 */
@Suppress("LongParameterList") // one member per wire field, in the wire's order
@Serializable
data class HistoryRowWire(
    @SerialName("operation_id") val operationId: String,
    val direction: String,
    val path: String,
    @SerialName("queued_at_ms") val queuedAtMs: Long,
    @SerialName("started_at_ms") val startedAtMs: Long?,
    @SerialName("finished_at_ms") val finishedAtMs: Long?,
    @SerialName("queue_wait_ms") val queueWaitMs: Long?,
    @SerialName("transfer_ms") val transferMs: Long?,
    @SerialName("bytes_total") val bytesTotal: Long?,
    @SerialName("bytes_done") val bytesDone: Long?,
    val result: String,
    @SerialName("error_class") val errorClass: String?,
    @SerialName("error_message") val errorMessage: String?,
    val attempts: Int?,
    @SerialName("max_attempts") val maxAttempts: Int?,
    @SerialName("next_try_at_ms") val nextTryAtMs: Long?,
    val source: String? = null,
    val operation: String? = null,
    val count: Int? = null,
    @SerialName("space_reason") val spaceReason: String? = null,
    @SerialName("first_paths") val firstPaths: List<String>? = null,
)

/** The row as the JSON object a `history.row` event carries. */
fun HistoryRowWire.toJsonObject(): JsonObject = IpcWire.json.encodeToJsonElement(HistoryRowWire.serializer(), this) as JsonObject

/** The order `history.list` applied, echoed when the request named one. */
@Serializable
data class HistoryOrderWire(
    val field: String,
    val direction: String,
)

/**
 * `history.list`'s success. [order] and [liveKeyset] are present only where the request named an order; [nextCursor] is
 * `null` (written) on the last page.
 */
@Suppress("LongParameterList") // one member per wire field, in the wire's order
@Serializable
data class HistoryListReply(
    @EncodeDefault val ok: Boolean = true,
    val rows: List<HistoryRowWire>,
    val order: HistoryOrderWire? = null,
    @SerialName("live_keyset") val liveKeyset: Boolean? = null,
    @SerialName("next_cursor") val nextCursor: String?,
    @SerialName("tail_seq") val tailSeq: Long,
    val incomplete: Boolean,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `history.subscribe`'s success: the sequence number the stream continues after. */
@Serializable
data class HistorySubscribedReply(
    @EncodeDefault val ok: Boolean = true,
    @SerialName("tail_seq") val tailSeq: Long,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `history.retry`'s success (a fresh admission or the replay of a stored one). */
@Serializable
data class HistoryRetryAcceptedReply(
    @EncodeDefault val ok: Boolean = true,
    @EncodeDefault val accepted: Boolean = true,
    @SerialName("operation_id") val operationId: String,
    @SerialName("request_id") val requestId: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `history.report`'s success. */
@Serializable
data class HistoryRecordedReply(
    @EncodeDefault val ok: Boolean = true,
    @EncodeDefault val recorded: Boolean = true,
    @SerialName("operation_id") val operationId: String,
    @SerialName("request_id") val requestId: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** A refusal of `history.retry` or `history.report` that names the request it answers (omitted where there was none to name). */
@Serializable
data class RequestRefusalReply(
    @EncodeDefault val ok: Boolean = false,
    val error: String,
    @SerialName("request_id") val requestId: String? = null,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** The history verbs' refusal where there is no history (a mirror, a file that would not open, a failed read). */
@Serializable
data class HistoryUnavailableReply(
    @EncodeDefault val ok: Boolean = false,
    @EncodeDefault val error: String = "history_unavailable",
    val reason: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}
