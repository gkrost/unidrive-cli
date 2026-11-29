package org.krost.unidrive.onedrive

import org.krost.unidrive.io.ensureDirectory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * The `delta_last_seen` file of a profile: when a delta pass last succeeded, the clock behind the "cursor is stale, deletions may
 * have aged out" warning (whose unit is days). The file is read once and kept in memory; a pass writes it only when the
 * stamp, cut to the hour, differs from the one on record. A poll every minute used to rewrite it, and create its directory,
 * 1,440 times a day (gkrost/unidrive-cli#1082).
 */
internal class DeltaSeenClock(
    private val file: Path,
    private val now: () -> Instant = Instant::now,
    // The seam of the tests: the write that reaches the disk.
    private val write: (Path, String) -> Unit = { path, text ->
        path.parent?.let { ensureDirectory(it) }
        Files.writeString(path, text)
    },
) {
    private var loaded = false
    private var lastSeen: Instant? = null

    /** The stamp on record, read from disk on the first call only; null when there is none or it cannot be read. */
    @Synchronized
    fun lastSeen(): Instant? {
        if (!loaded) {
            loaded = true
            lastSeen = runCatching { Instant.parse(Files.readString(file).trim()) }.getOrNull()
        }
        return lastSeen
    }

    /**
     * Stamps now, cut to the hour. Returns whether the file was written. A failed write is not an error (the clock is advisory)
     * and is tried again by the next pass.
     */
    @Synchronized
    fun record(): Boolean {
        val stamp = now().truncatedTo(ChronoUnit.HOURS)
        if (stamp == lastSeen()) return false
        val written = runCatching { write(file, stamp.toString()) }.isSuccess
        if (written) lastSeen = stamp
        return written
    }
}
