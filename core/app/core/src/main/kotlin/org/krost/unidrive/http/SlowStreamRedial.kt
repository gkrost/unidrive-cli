package org.krost.unidrive.http

import java.io.IOException

/**
 * #1415 (R2): a download stream that stays far below the rate this profile's downloads usually get is closed and asked again
 * from the bytes already on disk (`Range: bytes=N-`), instead of crawling for minutes on one slow connection.
 *
 * One download rides one connection; its rate is steady within the stream and differs widely between streams, and the stall
 * watchdog acts only when no byte arrives at all. The floor is [floorPercent] % of the median rate of this profile's recent
 * completed download streams ([DownloadRates]). A stream whose rate over the last [windowMs] is under it is re-dialled, at most
 * [maxRedials] times per download, so a line that is just slow finishes on its last connection instead of looping. No floor
 * until [minHistory] streams of at least [minSampleBytes] were seen, for an object smaller than [minObjectBytes], or when what is
 * left would arrive within one more window at the current rate. Off unless the profile asks ([KEY]).
 */
data class SlowStreamPolicy(
    val enabled: Boolean = false,
    val floorPercent: Int = DEFAULT_FLOOR_PERCENT,
    val windowMs: Long = DEFAULT_WINDOW_MS,
    val maxRedials: Int = DEFAULT_MAX_REDIALS,
    val minObjectBytes: Long = DEFAULT_MIN_OBJECT_BYTES,
    val minHistory: Int = DEFAULT_MIN_HISTORY,
    val minSampleBytes: Long = DEFAULT_MIN_SAMPLE_BYTES,
) {
    init {
        require(floorPercent in 1..MAX_FLOOR_PERCENT) { "floorPercent must be 1..$MAX_FLOOR_PERCENT, got $floorPercent" }
        require(windowMs > 0L) { "windowMs must be positive, got $windowMs" }
        require(maxRedials >= 0) { "maxRedials must not be negative, got $maxRedials" }
        require(minHistory >= 1) { "minHistory must be at least 1, got $minHistory" }
    }

    companion object {
        /** Profile key that turns the re-dial on (`true`); absent, blank or `false` keeps it off. */
        const val KEY = "download_slow_redial"

        const val DEFAULT_FLOOR_PERCENT = 25
        const val DEFAULT_WINDOW_MS = 20_000L
        const val DEFAULT_MAX_REDIALS = 3
        const val DEFAULT_MIN_OBJECT_BYTES = 32L * 1024 * 1024
        const val DEFAULT_MIN_HISTORY = 3

        // A smaller download says more about its round trips and TCP's ramp-up than about the line's rate.
        const val DEFAULT_MIN_SAMPLE_BYTES = 16L * 1024 * 1024
        private const val MAX_FLOOR_PERCENT = 99

        /** The policy of the profile key [KEY]: `true` turns it on with the defaults; absent, blank or `false` is off; anything else is refused. */
        fun resolve(raw: String?): SlowStreamPolicy {
            val text = raw?.trim().orEmpty()
            return when (text.lowercase()) {
                "", "false" -> SlowStreamPolicy()
                "true" -> SlowStreamPolicy(enabled = true)
                else -> throw IllegalArgumentException("$KEY must be true or false, got '$text'")
            }
        }
    }
}

/** The rates (bytes per second) of a profile's recent completed download streams, the newest [capacity] of them. */
class DownloadRates(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val rates = ArrayDeque<Double>()

    @Synchronized
    fun record(bytesPerSecond: Double) {
        if (!bytesPerSecond.isFinite() || bytesPerSecond <= 0.0) return
        rates.addLast(bytesPerSecond)
        while (rates.size > capacity) rates.removeFirst()
    }

    /** The median of the recorded rates, or null while fewer than [minSamples] are recorded. */
    @Synchronized
    fun median(minSamples: Int): Double? {
        if (rates.isEmpty() || rates.size < minSamples) return null
        val sorted = rates.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    val size: Int
        @Synchronized get() = rates.size

    companion object {
        const val DEFAULT_CAPACITY = 16
    }
}

/** One profile's slow-stream re-dial: its [policy] and the [rates] its completed streams left. */
class SlowStreams(
    val policy: SlowStreamPolicy,
    val rates: DownloadRates = DownloadRates(),
    private val clock: () -> Long = System::nanoTime,
) {
    /**
     * The gauge of one connection of a download of [objectSize] bytes that still has [remaining] bytes to bring, after
     * [redials] re-dials of this download. It is armed (it may throw [SlowStreamException]) only when the policy is on, a
     * re-dial is left, the object is large enough, the history holds enough streams and the caller can [resume] from the
     * bytes on disk; a gauge that is not armed only measures, for the history.
     */
    fun gauge(
        objectSize: Long,
        remaining: Long,
        redials: Int,
        resume: Boolean,
    ): StreamGauge {
        val eligible = policy.enabled && redials < policy.maxRedials && objectSize >= policy.minObjectBytes
        val median = if (eligible && resume) rates.median(policy.minHistory) else null
        return StreamGauge(median, policy, remaining, clock) { bytes, nanos ->
            if (bytes >= policy.minSampleBytes && nanos > 0L) rates.record(bytes * NANOS_PER_SECOND / nanos)
        }
    }

    private companion object {
        const val NANOS_PER_SECOND = 1e9
    }
}

/**
 * Measures one connection's body as it arrives ([onBytes]) and, when armed, throws [SlowStreamException] once the rate over
 * the last window is under the floor. [completed] hands the stream's rate to the history.
 */
class StreamGauge internal constructor(
    private val medianBytesPerSecond: Double?,
    policy: SlowStreamPolicy,
    private val remaining: Long,
    private val clock: () -> Long,
    private val onCompleted: (bytes: Long, nanos: Long) -> Unit,
) {
    private val floor = medianBytesPerSecond?.let { it * policy.floorPercent / PERCENT }
    private val windowNanos = policy.windowMs * NANOS_PER_MILLI
    private val sampleNanos = maxOf(1L, windowNanos / SAMPLES_PER_WINDOW)
    private val start = clock()

    // (time, bytes so far), oldest first; the rate over the last window is measured from the newest sample at least a window old.
    private val sampleTimes = ArrayDeque<Long>().apply { addLast(start) }
    private val sampleBytes = ArrayDeque<Long>().apply { addLast(0L) }

    /** The bytes this connection brought. */
    var bytes = 0L
        private set

    /** True when this gauge may end the stream. */
    val armed: Boolean get() = floor != null

    /** [count] more bytes arrived. Throws [SlowStreamException] when the stream has stayed under the floor for a window. */
    fun onBytes(count: Int) {
        bytes += count
        val limit = floor ?: return
        val now = clock()
        if (now - sampleTimes.last() >= sampleNanos) {
            sampleTimes.addLast(now)
            sampleBytes.addLast(bytes)
        }
        if (now - start < windowNanos) return
        while (sampleTimes.size > 1 && now - sampleTimes[1] >= windowNanos) {
            sampleTimes.removeFirst()
            sampleBytes.removeFirst()
        }
        val span = now - sampleTimes.first()
        if (span <= 0L) return
        val rate = (bytes - sampleBytes.first()) * NANOS_PER_SECOND / span
        if (rate >= limit) return
        // What is left arrives within one more window at this rate: a new connection would not pay for itself.
        if (rate > 0.0 && (remaining - bytes) / rate * NANOS_PER_SECOND < windowNanos) return
        throw SlowStreamException(rate, medianBytesPerSecond ?: 0.0)
    }

    /** The stream ended whole: its rate goes to the history (when it is large enough to say something). */
    fun completed(total: Long = bytes) = onCompleted(total, clock() - start)

    private companion object {
        const val PERCENT = 100.0
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_SECOND = 1e9
        const val SAMPLES_PER_WINDOW = 10L
    }
}

/** A download stream stayed under the slow-stream floor: the caller closes it and asks again from the bytes on disk. */
class SlowStreamException(
    val bytesPerSecond: Double,
    val medianBytesPerSecond: Double,
) : IOException("the download stream stayed under the slow-stream floor (${bytesPerSecond.toLong()} B/s against a median of ${medianBytesPerSecond.toLong()} B/s)")
