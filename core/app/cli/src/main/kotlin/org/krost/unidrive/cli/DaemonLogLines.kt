package org.krost.unidrive.cli

/**
 * The log helpers of a daemon, beside [DaemonRuntime] (which they would grow past its sizeRatchet baseline): the mount
 * daemon's one start-up limits line (the build and profile every line carries: [stampDaemonLog]).
 */

/** The effective limits a mount daemon runs at — configured where the profile sets them (issue#72) — for one INFO line at start. Numbers only. */
internal fun hydrationLimitsLine(
    transfers: Int,
    uploadQueueDepth: Int,
    cacheAccessGraceMs: Long,
): String = "hydration limits: $transfers concurrent transfers, upload queue depth $uploadQueueDepth, cache access grace ${cacheAccessGraceMs / 1000} s"
