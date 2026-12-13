@file:OptIn(ExperimentalSerializationApi::class)

package org.krost.unidrive.ipc

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * `vault.internxt_password.set`'s success. [staleMarker] is present (as `stale_marker: true`) only when the vault write
 * committed but the stale sealing marker beside it could not be removed (#1386, #1494); the line of a clean write is
 * `{"ok":true}`, as an older client always read it, and an older client ignores the member.
 */
@Serializable
data class InternxtPasswordSetReply(
    @EncodeDefault val ok: Boolean = true,
    @SerialName("stale_marker") val staleMarker: Boolean = false,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/**
 * `vault.internxt_password.clear`'s success: [removed] says whether there was an entry. [staleMarker] as for
 * [InternxtPasswordSetReply].
 */
@Serializable
data class InternxtPasswordClearReply(
    @EncodeDefault val ok: Boolean = true,
    val removed: Boolean,
    @SerialName("stale_marker") val staleMarker: Boolean = false,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** The pause of `daemon.pause`'s reply; [untilMs] is present only for a timed pause. */
@Serializable
data class PausedState(
    val reason: String,
    @SerialName("since_ms") val sinceMs: Long,
    val auto: Boolean,
    @SerialName("until_ms") val untilMs: Long? = null,
)

/** `daemon.pause`'s success. */
@Serializable
data class PauseReply(
    @EncodeDefault val ok: Boolean = true,
    val paused: PausedState,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** A percentile pair of a metrics row; a pair no attempt could provide is `null`. */
@Serializable
data class MetricsPercentiles(
    val p50: Long?,
    val p95: Long?,
)

/** One per-minute roll-up row of `metrics.query`. */
@Suppress("LongParameterList") // one member per wire field, in the wire's order
@Serializable
data class MetricsSeriesRow(
    @SerialName("minute_ms") val minuteMs: Long,
    val partial: Boolean,
    val provider: String,
    @SerialName("endpoint_class") val endpointClass: String,
    val attempts: Int,
    val outcomes: Map<String, Int>,
    val throttled: Int,
    val retries: Int,
    @SerialName("headers_ms") val headersMs: MetricsPercentiles,
    @SerialName("total_ms") val totalMs: MetricsPercentiles,
    @SerialName("bytes_up") val bytesUp: Long?,
    @SerialName("bytes_down") val bytesDown: Long?,
)

/** `metrics.query`'s success; the nullable members are written as `null` where no value is known. */
@Suppress("LongParameterList") // one member per wire field, in the wire's order
@Serializable
data class MetricsQueryReply(
    @EncodeDefault val ok: Boolean = true,
    val recording: Boolean,
    @SerialName("from_ms") val fromMs: Long,
    @SerialName("to_ms") val toMs: Long,
    @SerialName("step_ms") val stepMs: Long,
    @SerialName("has_data") val hasData: Boolean,
    val truncated: Boolean,
    @SerialName("incomplete_since_ms") val incompleteSinceMs: Long?,
    @SerialName("oldest_minute_ms") val oldestMinuteMs: Long?,
    @SerialName("endpoint_classes") val endpointClasses: List<String>,
    val series: List<MetricsSeriesRow>,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `sync.enumerate`'s success: the job whose `enumerate.done` event follows. */
@Serializable
data class EnumerateStartedReply(
    @EncodeDefault val ok: Boolean = true,
    @SerialName("job_id") val jobId: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/**
 * The verdict of `ignore.explain` for one path. The single form is the reply itself, with [ok] `true`; in a batch the
 * result carries no `ok` (it stays null and is omitted). The rule members are `null` where no rule decided.
 */
@Suppress("LongParameterList") // one member per wire field, in the wire's order
@Serializable
data class IgnoreVerdict(
    val ok: Boolean? = null,
    val path: String,
    val excluded: Boolean,
    val ignored: Boolean,
    val layer: String?,
    val file: String?,
    val line: Int?,
    val pattern: String?,
    @SerialName("decided_at") val decidedAt: String?,
    val reason: String?,
    @SerialName("exclude_pattern") val excludePattern: String?,
) : IgnoreBatchItem

/** A batch entry the single form would have refused: [path] as sent (`null` where it was no string) and the token. */
@Serializable
data class IgnoreItemRefusal(
    val path: String?,
    val error: String,
) : IgnoreBatchItem

/** An entry of a batched `ignore.explain`: a verdict, or the refusal of that one path. */
@Serializable(with = IgnoreBatchItemSerializer::class)
sealed interface IgnoreBatchItem : IpcLine {
    override fun encode(): String =
        when (this) {
            is IgnoreVerdict -> IpcWire.encode(IgnoreVerdict.serializer(), this)
            is IgnoreItemRefusal -> IpcWire.encode(IgnoreItemRefusal.serializer(), this)
        }
}

object IgnoreBatchItemSerializer : JsonContentPolymorphicSerializer<IgnoreBatchItem>(IgnoreBatchItem::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<IgnoreBatchItem> =
        if ("error" in (element as JsonObject)) IgnoreItemRefusal.serializer() else IgnoreVerdict.serializer()
}

/** A batched `ignore.explain`'s success: one entry per requested path, in request order. */
@Serializable
data class IgnoreBatchReply(
    @EncodeDefault val ok: Boolean = true,
    val results: List<IgnoreBatchItem>,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `ignore.explain`'s refusal of a batch over the cap. */
@Serializable
data class TooManyPathsReply(
    @EncodeDefault val ok: Boolean = false,
    @EncodeDefault val error: String = "too_many_paths",
    val max: Int,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `auth.logout`'s success; [revoked] is `null` where nothing was asked of the provider. */
@Serializable
data class AuthLogoutReply(
    @EncodeDefault val ok: Boolean = true,
    val revoked: Boolean?,
    val revocation: String,
    @SerialName("credentials_removed") val credentialsRemoved: Boolean,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `auth.logout`'s refusal while uploads are on their way: the counts and the first few paths. */
@Serializable
data class UploadsPendingReply(
    @EncodeDefault val ok: Boolean = false,
    @EncodeDefault val error: String = "uploads_pending",
    val pending: Int,
    val failed: Int,
    val paths: List<String>,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}
