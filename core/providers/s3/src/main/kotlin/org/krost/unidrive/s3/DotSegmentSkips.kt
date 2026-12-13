package org.krost.unidrive.s3

/**
 * Keys with a `.` or `..` segment cannot be addressed (see [S3Keys]), so a listing leaves them out. Each is named in a WARN,
 * the first [LOGGED_KEYS] of a listing; the rest are only counted, and [summarise] says how many.
 */
internal class DotSegmentSkips {
    private var skipped = 0

    fun admits(key: String): Boolean {
        if (!S3Keys.hasDotSegment(key)) return true
        if (++skipped <= LOGGED_KEYS) LOG.warn("Leaving out S3 key '{}': it has a '.' or '..' path segment and cannot be addressed", org.krost.unidrive.io.LogPath.of(key))
        if (skipped <= LOGGED_KEYS) LOG.debug("Leaving out S3 key '{}': it has a '.' or '..' path segment and cannot be addressed", key)
        return false
    }

    fun summarise(log: org.slf4j.Logger) {
        if (skipped > LOGGED_KEYS) log.warn("Left out {} S3 key(s) with a '.' or '..' path segment; the first {} are named above", skipped, LOGGED_KEYS)
    }

    private companion object {
        const val LOGGED_KEYS = 20
        val LOG: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(S3Provider::class.java)
    }
}
