package org.krost.unidrive.http

import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * #1407: a writer of a download's staging file tells a reader of the growing file that bytes it may have read are gone.
 *
 * A streamed `open_read` names the staging file to its client while the download writes it. A writer that empties or replaces
 * that file (a ranged request answered 200, a partial cut back to its record, a failed attempt's file deleted before the retry)
 * calls [dropped] for the download's destination AFTER the bytes are gone. The reader [watch]es the destination and reads its
 * count before it names the file, so a drop between its last look and the end of the download is still counted against it:
 * no poll has to see the shorter file.
 *
 * Only watched destinations count; a writer whose destination nobody watches pays one map lookup.
 */
object StagingDrops {
    private val watchers = ConcurrentHashMap<Path, () -> Unit>()

    /** Counts the drops of [destination] with [onDropped] until [unwatch]. */
    fun watch(
        destination: Path,
        onDropped: () -> Unit,
    ) {
        watchers[key(destination)] = onDropped
    }

    fun unwatch(
        destination: Path,
        onDropped: () -> Unit,
    ) {
        watchers.remove(key(destination), onDropped)
    }

    /** Bytes of the staging file of [destination] that a reader may have read are gone. */
    fun dropped(destination: Path) {
        if (watchers.isEmpty()) return
        watchers[key(destination)]?.invoke()
    }

    private fun key(p: Path): Path = p.toAbsolutePath().normalize()
}
