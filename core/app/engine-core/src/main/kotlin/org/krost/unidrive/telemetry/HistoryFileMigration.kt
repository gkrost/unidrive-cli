package org.krost.unidrive.telemetry

import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * gkrost/unidrive-cli#1181: the transfer history file was `telemetry.db`, a name that reads as telemetry although
 * nothing in it leaves the machine; it is [CURRENT_NAME] now. [resolve] renames an old file in place, with its
 * `-wal` and `-shm`, and returns the path the history is opened at.
 */
object HistoryFileMigration {
    const val CURRENT_NAME = "history.db"
    const val LEGACY_NAME = "telemetry.db"
    private val SIDES = listOf("-wal", "-shm")
    private val log = LoggerFactory.getLogger(HistoryFileMigration::class.java)

    /**
     * The history file of the profile folder [dir]. Only the old file: renamed to the new name (the sidecars first, the
     * database last, so a stop in between still finds the old name and finishes at the next start). Both: the new one
     * wins and the old one is left as it is, with one log line. A rename that fails leaves the old file where it was and
     * returns its path, so the history stays readable and the next start tries again. [move] is a test seam.
     */
    fun resolve(dir: Path): Path = resolve(dir) { from, to -> Files.move(from, to, StandardCopyOption.ATOMIC_MOVE) }

    fun resolve(
        dir: Path,
        move: (from: Path, to: Path) -> Unit,
    ): Path {
        val old = dir.resolve(LEGACY_NAME)
        val new = dir.resolve(CURRENT_NAME)
        if (!Files.exists(old)) return new
        if (Files.exists(new)) {
            log.warn("Both {} and {} exist in the profile folder; using {}, and {} is ignored from now on", LEGACY_NAME, CURRENT_NAME, CURRENT_NAME, LEGACY_NAME)
            return new
        }
        val moved = mutableListOf<Pair<Path, Path>>()
        try {
            for (side in SIDES) {
                val from = dir.resolve(LEGACY_NAME + side)
                if (!Files.exists(from)) continue
                val to = dir.resolve(CURRENT_NAME + side)
                Files.deleteIfExists(to) // a sidecar of no database
                move(from, to)
                moved += from to to
            }
            move(old, new)
        } catch (e: IOException) {
            for ((from, to) in moved.asReversed()) runCatching { move(to, from) }
            // The message of a move failure is the file's path, so it stays on the DEBUG line beside (issue #1161);
            // the two names in the template are fixed constants, the same for every install.
            log.warn("Could not rename {} to {} ({}); using {} as it is", LEGACY_NAME, CURRENT_NAME, e.javaClass.simpleName, LEGACY_NAME)
            log.debug("Could not rename {} to {} ({}: {}); using {} as it is", LEGACY_NAME, CURRENT_NAME, e.javaClass.simpleName, e.message, LEGACY_NAME)
            return old
        }
        log.info("Renamed {} to {}", LEGACY_NAME, CURRENT_NAME)
        return new
    }
}
