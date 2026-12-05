package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.ipc.ErrorReply
import org.krost.unidrive.ipc.MetricsPercentiles
import org.krost.unidrive.ipc.MetricsQueryReply
import org.krost.unidrive.ipc.MetricsSeriesRow
import org.krost.unidrive.telemetry.RequestMetricsRecorder
import org.krost.unidrive.telemetry.RollupQuery
import org.krost.unidrive.telemetry.RollupResult
import org.krost.unidrive.telemetry.RollupRow
import org.slf4j.LoggerFactory
import java.sql.SQLException

/**
 * IPC verb handler for `metrics.query` (READ class, `IpcAuth.VERB_CLASSES`): the per-minute roll-ups of the
 * request-attempt metrics of this daemon's profile (docs/dev/specs/request-metrics.md).
 *
 * Request: `{"verb":"metrics.query", "from_ms":?, "to_ms":?, "endpoint_class":?, "limit":?}`. The range is
 * `[from_ms, to_ms)` in epoch milliseconds and defaults to the last hour including the open minute;
 * `endpoint_class` is one class exactly as `endpoint_classes` lists it; `limit` is 1 to
 * [RollupQuery.MAX_LIMIT] rows (default [RollupQuery.DEFAULT_LIMIT]). A refusal is `invalid_range`,
 * `invalid_endpoint_class` or `invalid_limit` and changes nothing.
 *
 * Reply: `recording` says whether this daemon records at all (a mirror daemon, or a history that could not be
 * opened, does not); `has_data` whether the series holds a row. **No data is an empty `series` with
 * `has_data:false`, never a row of zeros**; a percentile or byte sum that no attempt could provide is `null`.
 * `oldest_minute_ms` is where the file's data begins, `incomplete_since_ms` the first time attempts were lost
 * (null: none known), `truncated` that `limit` cut the series. A series row with `partial:true` is a minute that
 * is not over: its numbers still grow.
 */
class MetricsRpcHandler(
    private val metrics: RequestMetricsRecorder?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun query(jsonRequest: String): String {
        val body = jsonRequest.asJsonObjectOrNull() ?: JsonObject(emptyMap())
        val now = clock()
        val defaultTo = (Math.floorDiv(now, MINUTE_MS) + 1) * MINUTE_MS
        val from = body.nonNegativeLong("from_ms")
        val to = body.nonNegativeLong("to_ms")
        if (from == INVALID || to == INVALID) return INVALID_RANGE
        val toMs = to ?: defaultTo
        val fromMs = from ?: (toMs - DEFAULT_RANGE_MS).coerceAtLeast(0)
        if (fromMs >= toMs) return INVALID_RANGE

        val endpoint = body["endpoint_class"]
        val endpointClass =
            when {
                endpoint == null || endpoint is JsonNull -> null
                endpoint is JsonPrimitive && endpoint.isString && endpoint.content.length in 1..MAX_ENDPOINT_CHARS -> endpoint.content
                else -> return INVALID_ENDPOINT_CLASS
            }
        val limitElement = body["limit"]
        val limit =
            when {
                limitElement == null || limitElement is JsonNull -> RollupQuery.DEFAULT_LIMIT
                else -> limitElement.strictLongOrNull()?.takeIf { it in 1..RollupQuery.MAX_LIMIT.toLong() }?.toInt()
                    ?: return INVALID_LIMIT
            }

        val recorder = metrics ?: return reply(fromMs, toMs, recording = false, result = null, incompleteSince = null, now = now)
        return try {
            val result = recorder.query(RollupQuery(fromMs, toMs, endpointClass, limit))
            val since = recorder.incompleteSinceMs() ?: if (recorder.stats.incomplete) now else null
            reply(fromMs, toMs, recording = true, result = result, incompleteSince = since, now = now)
        } catch (e: SQLException) {
            log.warn("metrics.query: the metrics file cannot be read ({}: {})", e.javaClass.simpleName, e.message)
            UNAVAILABLE
        }
    }

    private fun JsonObject.nonNegativeLong(key: String): Long? {
        val element = this[key] ?: return null
        if (element is JsonNull) return null
        val value = element.strictLongOrNull()
        return if (value == null || value < 0) INVALID else value
    }

    private fun reply(
        fromMs: Long,
        toMs: Long,
        recording: Boolean,
        result: RollupResult?,
        incompleteSince: Long?,
        now: Long,
    ): String =
        MetricsQueryReply(
            recording = recording,
            fromMs = fromMs,
            toMs = toMs,
            stepMs = MINUTE_MS,
            hasData = result?.rows?.isNotEmpty() ?: false,
            truncated = result?.truncated ?: false,
            incompleteSinceMs = incompleteSince,
            oldestMinuteMs = result?.oldestMinuteMs,
            endpointClasses = result?.endpointClasses?.toList() ?: emptyList(),
            series = (result?.rows ?: emptyList()).map { it.toWire(now) },
        ).encode()

    private fun RollupRow.toWire(now: Long): MetricsSeriesRow =
        MetricsSeriesRow(
            minuteMs = minuteMs,
            partial = minuteMs + MINUTE_MS > now,
            provider = provider,
            endpointClass = endpointClass,
            attempts = attempts,
            outcomes = outcomes,
            throttled = throttled,
            retries = retries,
            headersMs = MetricsPercentiles(headersP50Ms, headersP95Ms),
            totalMs = MetricsPercentiles(totalP50Ms, totalP95Ms),
            bytesUp = bytesUp,
            bytesDown = bytesDown,
        )

    companion object {
        private val log = LoggerFactory.getLogger(MetricsRpcHandler::class.java)
        private const val MINUTE_MS = 60_000L
        private const val DEFAULT_RANGE_MS = 60 * MINUTE_MS
        private const val MAX_ENDPOINT_CHARS = 200
        private const val INVALID = -1L

        private val INVALID_RANGE = refusal("invalid_range")
        private val INVALID_ENDPOINT_CLASS = refusal("invalid_endpoint_class")
        private val INVALID_LIMIT = refusal("invalid_limit")
        private val UNAVAILABLE = refusal("unavailable")

        private fun refusal(error: String): String = ErrorReply(error = error).encode()
    }
}
