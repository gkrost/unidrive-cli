package org.krost.unidrive.http

/**
 * Size-adaptive request timeouts for data-plane uploads (and downloads of known size).
 *
 * A flat 10-minute `requestTimeoutMillis` kills a still-progressing 5 GiB PUT at 1 MB/s; the timeout here
 * is the body size at a minimum-throughput floor instead.
 *
 * `SOCKET_TIMEOUT_MS` is a read-idle watchdog: during a PUT to a peer that stays silent until the response it
 * fires after that interval no matter how fast the body flows, and over TLS Ktor reports it as "the server
 * prematurely closed the connection". Every observed cut landed within ~1.5 s of the limit. A read-idle timer
 * cannot tell slow from stuck during a PUT, so a watchable body runs under [withUploadWatchdog]: cut only when
 * no body byte was written for [UPLOAD_IDLE_WINDOW_MS], or the server did not answer within
 * [computeResponseWaitMs] after the body was sent. The engine's own timeouts become the outer net of
 * [computeWatchedOuterLimitMs].
 */
public object UploadTimeoutPolicy {
    /** Per-PUT request-timeout floor; equals `HttpDefaults.REQUEST_TIMEOUT_MS`, so small files see no change. */
    public const val DEFAULT_FLOOR_MS: Long = 600_000L

    /** Minimum sustained throughput assumed (50 KiB/s): catches a 1 byte/s slow-loris write, rides out dips. */
    public const val DEFAULT_MIN_THROUGHPUT_BYTES_PER_SECOND: Long = 50L * 1024

    /**
     * Request timeout in ms for [fileSize] bytes at [minThroughputBytesPerSecond]; never below [floorMs]
     * (including `fileSize <= 0`). A non-positive throughput opts out: [Long.MAX_VALUE].
     */
    public fun computeRequestTimeoutMs(
        fileSize: Long,
        floorMs: Long = DEFAULT_FLOOR_MS,
        minThroughputBytesPerSecond: Long = DEFAULT_MIN_THROUGHPUT_BYTES_PER_SECOND,
    ): Long {
        if (minThroughputBytesPerSecond <= 0L) return Long.MAX_VALUE
        if (fileSize <= 0L) return floorMs

        // Ceiling-divide: a byte spilling past a whole second gets that next second too.
        val seconds =
            fileSize / minThroughputBytesPerSecond +
                if (fileSize % minThroughputBytesPerSecond > 0L) 1L else 0L

        // Clamp so the *1000 below cannot overflow.
        if (seconds > Long.MAX_VALUE / 1000L) return Long.MAX_VALUE
        return maxOf(floorMs, seconds * 1000L)
    }

    /**
     * How long a watched upload may write no body byte before [withUploadWatchdog] cuts it: long enough for a
     * Wi-Fi roam or TCP retransmission backoff. Progress is counted per 64 KiB chunk the body channel accepts,
     * and the channel drains in steps of up to 1 MiB (Ktor's CHANNEL_MAX_SIZE): 102 s at 10 KiB/s, inside
     * the window.
     */
    public const val UPLOAD_IDLE_WINDOW_MS: Long = 120_000L

    /**
     * The least time the server gets to answer after the last body byte: socket buffers drain and the object is
     * stored. Larger bodies get more via [RESPONSE_WAIT_MIN_THROUGHPUT_BYTES_PER_SECOND].
     */
    public const val RESPONSE_WAIT_FLOOR_MS: Long = 300_000L

    /** Rate at which the server is assumed to store what it received, for the size-dependent part of [computeResponseWaitMs]. */
    public const val RESPONSE_WAIT_MIN_THROUGHPUT_BYTES_PER_SECOND: Long = 10L * 1024 * 1024

    /** How long [withUploadWatchdog] waits for the answer to a [fileSize]-byte upload: the larger of [floorMs] and the size at the throughput above. */
    public fun computeResponseWaitMs(
        fileSize: Long,
        floorMs: Long = RESPONSE_WAIT_FLOOR_MS,
    ): Long = computeRequestTimeoutMs(fileSize, floorMs, RESPONSE_WAIT_MIN_THROUGHPUT_BYTES_PER_SECOND)

    /**
     * The engine's own socket and request timeout for a watched upload of [fileSize] bytes, the outer net behind
     * [withUploadWatchdog]. The read-idle socket timer runs from request start, so it must not fire before the
     * watchdog can: body time at [minThroughputBytesPerSecond] plus one idle window and the response wait.
     */
    public fun computeWatchedOuterLimitMs(
        fileSize: Long,
        minThroughputBytesPerSecond: Long,
        idleWindowMs: Long,
        responseWaitMs: Long,
    ): Long {
        val body = computeRequestTimeoutMs(fileSize, DEFAULT_FLOOR_MS, minThroughputBytesPerSecond)
        val sum = body + idleWindowMs + responseWaitMs
        // An opted-out body bound (Long.MAX_VALUE) stays unbounded.
        return if (sum < body) Long.MAX_VALUE else sum
    }

    /**
     * True when an IOException surfaced at about the socket-watchdog limit, so the cut was almost certainly our
     * read-idle watchdog and not the server (over TLS the two look alike). The 5 % slack absorbs teardown time;
     * a real close that early is misclassified, which only changes log wording.
     */
    public fun isSocketWatchdogCut(elapsedMs: Long, socketTimeoutMs: Long): Boolean =
        elapsedMs >= socketTimeoutMs * 95L / 100L
}
