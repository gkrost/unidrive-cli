package org.krost.unidrive.http

import java.io.IOException

/**
 * #1415 (R2): a download stream that stays far below the rate this profile's downloads usually get is closed and asked again
 * from the bytes already on disk (`Range: bytes=N-`), instead of crawling for minutes on one slow connection.
 *
 * One download rides one connection; its rate is steady within the stream and differs widely between streams, and the stall
 * watchdog acts only when no byte arrives at all. The floor is [floorPercent] % of the median line rate of this profile's
 * recent completed download streams ([DownloadRates], [SlowStreams]). A stream whose line rate over the last [windowMs] is under
 * it is re-dialled, at most [maxRedials] times per download, so a line that is just slow finishes on its last connection
 * instead of looping. No floor until [minHistory] streams of at least [minSampleBytes] were seen, for an object smaller than
 * [minObjectBytes], or when what is left would arrive within one more window at the current rate. Off unless the profile asks
 * ([KEY]).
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

/**
 * The line rates (bytes per second, see [SlowStreams]) of a profile's recent completed download streams, the newest [capacity]
 * of them. Only streams that complete enter it, so on a line that has become slow the median keeps its old value for longer and
 * the floor stays high until enough slow streams have completed; with a capacity of 16 that lag is accepted.
 */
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

/**
 * One profile's slow-stream re-dial: its [policy], the [rates] its completed streams left, and the download streams open now.
 *
 * Streams that run together share the line, so a rate is compared and recorded per line, not per stream: a stream's rate times
 * the average number of download streams that were open beside it (itself included) over the same span. Four healthy streams
 * at a quarter of the solo rate each are as fast as one solo stream; one of four far below its share is not. The average is the
 * time integral of the open-stream count, so streams that start or stop inside a window count for the part of it they were open.
 */
class SlowStreams(
    val policy: SlowStreamPolicy,
    val rates: DownloadRates = DownloadRates(),
    private val clock: () -> Long = System::nanoTime,
) {
    private var open = 0
    private var openNanos = 0.0 // the integral of [open] over time, in stream-nanoseconds, up to [changedAt]
    private var changedAt = clock()

    /** The download streams open now (gauges not yet closed). */
    val openStreams: Int
        @Synchronized get() = open

    /**
     * The integral of the open-stream count up to [now]: the difference of two readings over their span is the average count. A
     * [now] read before the last open or close (another thread's, under the lock) counts no span after that change, never a negative one.
     */
    @Synchronized
    internal fun streamTime(now: Long): Double = openNanos + open.toDouble() * maxOf(0L, now - changedAt)

    /** One more stream is open from now: answers now (read under the lock, so opens and closes stay in clock order) and the integral then. */
    @Synchronized
    internal fun opened(): Pair<Long, Double> {
        val now = clock()
        openNanos = streamTime(now)
        changedAt = maxOf(changedAt, now)
        open++
        return now to openNanos
    }

    @Synchronized
    internal fun closed() {
        val now = clock()
        openNanos = streamTime(now)
        changedAt = maxOf(changedAt, now)
        open = maxOf(0, open - 1)
    }

    /**
     * The gauge of one connection of a download of [objectSize] bytes that still has [remaining] bytes to bring, after [redials]
     * re-dials of this download. It counts as an open stream until it is closed ([StreamGauge.close], [StreamGauge.completed]).
     * It is armed (it may throw [SlowStreamException]) only when the policy is on, a re-dial is left, the object is large enough,
     * the history holds enough streams and the caller can [resume] from the bytes on disk; a gauge that is not armed only measures.
     */
    fun gauge(
        objectSize: Long,
        remaining: Long,
        redials: Int,
        resume: Boolean,
    ): StreamGauge {
        val eligible = policy.enabled && redials < policy.maxRedials && objectSize >= policy.minObjectBytes
        val median = if (eligible && resume) rates.median(policy.minHistory) else null
        return StreamGauge(this, median, policy, remaining, clock) { lineBytesPerSecond, bytes ->
            if (bytes >= policy.minSampleBytes) rates.record(lineBytesPerSecond)
        }
    }
}

/**
 * Measures one connection's body as it arrives ([onBytes]) and, when armed, throws [SlowStreamException] once its line rate
 * (see [SlowStreams]) over the last window is under the floor. [completed] hands the stream's line rate to the history and
 * closes it; [close] ends its count as an open stream (once, whatever ends the body).
 */
class StreamGauge internal constructor(
    private val streams: SlowStreams,
    private val medianBytesPerSecond: Double?,
    policy: SlowStreamPolicy,
    private val remaining: Long,
    private val clock: () -> Long,
    private val onCompleted: (lineBytesPerSecond: Double, bytes: Long) -> Unit,
) : AutoCloseable {
    private val floor = medianBytesPerSecond?.let { it * policy.floorPercent / PERCENT }
    private val windowNanos = policy.windowMs * NANOS_PER_MILLI
    private val sampleNanos = maxOf(1L, windowNanos / SAMPLES_PER_WINDOW)
    private val start: Long
    private val startStreamTime: Double

    init {
        val (now, streamTime) = streams.opened()
        start = now
        startStreamTime = streamTime
    }

    private var closed = false

    // (time, bytes so far, stream time), oldest first; the rate over the last window is measured from the newest sample at least a window old.
    private val sampleTimes = ArrayDeque<Long>().apply { addLast(start) }
    private val sampleBytes = ArrayDeque<Long>().apply { addLast(0L) }
    private val sampleStreamTimes = ArrayDeque<Double>().apply { addLast(startStreamTime) }

    /** The bytes this connection brought. */
    var bytes = 0L
        private set

    /** True when this gauge may end the stream. */
    val armed: Boolean get() = floor != null

    /** [count] more bytes arrived. Throws [SlowStreamException] when the stream's line rate has stayed under the floor for a window. */
    fun onBytes(count: Int) {
        bytes += count
        val limit = floor ?: return
        val now = clock()
        if (now - sampleTimes.last() >= sampleNanos) {
            sampleTimes.addLast(now)
            sampleBytes.addLast(bytes)
            sampleStreamTimes.addLast(streams.streamTime(now))
        }
        if (now - start < windowNanos) return
        while (sampleTimes.size > 1 && now - sampleTimes[1] >= windowNanos) {
            sampleTimes.removeFirst()
            sampleBytes.removeFirst()
            sampleStreamTimes.removeFirst()
        }
        val span = now - sampleTimes.first()
        if (span <= 0L) return
        val rate = (bytes - sampleBytes.first()) * NANOS_PER_SECOND / span
        if (rate >= limit) return // at the floor on its own: no need to ask how many share the line
        val sharing = averageStreams(sampleStreamTimes.first(), streams.streamTime(now), span)
        if (rate * sharing >= limit) return
        // What is left arrives within one more window at this rate: a new connection would not pay for itself.
        if (rate > 0.0 && (remaining - bytes) / rate * NANOS_PER_SECOND < windowNanos) return
        throw SlowStreamException(rate, medianBytesPerSecond ?: 0.0, sharing)
    }

    /** The stream ended whole: its line rate goes to the history (when it is large enough to say something), and it closes. */
    fun completed(total: Long = bytes) {
        val now = clock()
        val span = now - start
        if (!closed && span > 0L) {
            val sharing = averageStreams(startStreamTime, streams.streamTime(now), span)
            if (sharing <= SOLO_SHARING) onCompleted(total * NANOS_PER_SECOND / span, total)
        }
        close()
    }

    override fun close() {
        if (closed) return
        closed = true
        streams.closed()
    }

    // The average count of open streams over [span]; at least 1, this stream itself.
    private fun averageStreams(
        from: Double,
        to: Double,
        span: Long,
    ): Double = maxOf(1.0, (to - from) / span)

    private companion object {
        const val PERCENT = 100.0
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_SECOND = 1e9
        const val SAMPLES_PER_WINDOW = 10L
        private const val SOLO_SHARING = 1.1 // above this life-average count of streams a completed one leaves no rate
    }
}

/**
 * A download stream stayed under the slow-stream floor: the caller closes it and asks again from the bytes on disk.
 * [bytesPerSecond] is the stream's own rate over the window, [streams] the average count of download streams open over it.
 */
class SlowStreamException(
    val bytesPerSecond: Double,
    val medianBytesPerSecond: Double,
    val streams: Double = 1.0,
) : IOException(
        "the download stream stayed under the slow-stream floor (${bytesPerSecond.toLong()} B/s, " +
            "${String.format(java.util.Locale.ROOT, "%.1f", streams)} streams open, " +
            "against a median of ${medianBytesPerSecond.toLong()} B/s)",
    )
