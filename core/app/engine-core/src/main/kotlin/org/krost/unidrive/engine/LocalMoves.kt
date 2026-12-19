package org.krost.unidrive.engine

import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.slf4j.Logger
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * gkrost/unidrive-cli#1597: a listing that began before the engine itself moved a row must not move it back. The mount's
 * enumeration lists first and merges later, and a rename applied through the mount can land in between (a client replaying
 * its journal right after a restart). The listing still shows the item at its old path, and the merge, finding the item by
 * its id at the new one, read that as a rename the cloud made and wrote the old name back. On a provider whose ids are paths
 * (localfs) the next listing then saw the new name as new items and reaped the rows: the renamed tree was deleted and
 * re-created in the view, which a client turns into deletes.
 *
 * A listing older than a mount write is recognised by time: the mount's move stamps the moved row as a local change
 * (`changed_by=local`, `changed_at_ms`, gkrost/unidrive-cli#849, in MoveRecord.follow), and the gather says when its listing
 * began ([listingBegan]: a resumed scan's own start, else the gather's). The stamp is in state.db, so it holds across a kill
 * and a restart. A delivery that would MOVE a row is held back ([keepsBack]) when that row, or a folder above it, was changed
 * locally at or after the listing began: the row stays where the engine put it, and the next listing, begun after the
 * write, decides. A delivery that leaves the row where it is merges as before. Holding back only defers a move by one
 * listing; a same millisecond counts as after (deferred), never as before.
 *
 * The mount's merge only (RemoteGather.moveRenamedFolders, and RemoteGather.updateRemoteEntries with keepPendingUploads):
 * the mirror plans its own moves from the listing.
 */
class LocalMoves(
    private val db: StateDatabase,
    private val log: Logger,
) {
    @Volatile
    private var listedSince: Instant? = null

    // The delivery keys this listing held back, so that the merge leaves them out; and so the log names each once.
    private val keptBack: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The listing a later merge applies began at [at]. */
    fun listingBegan(at: Instant) {
        listedSince = at
        keptBack.clear()
    }

    /** Whether the delivery at [deliveredAt] that would move [row] is held back (see the class). */
    fun keepsBack(
        row: SyncEntry,
        deliveredAt: String,
    ): Boolean {
        val since = listedSince?.toEpochMilli() ?: return false
        val above = foldersAbove(row.path)
        val changed = (listOf(row) + db.getEntriesByPaths(above).values).firstOrNull { changedLocallySince(it, since) } ?: return false
        if (keptBack.add(deliveredAt) && changed === row) {
            log.info(
                "a listing older than the engine's own change of {} is not applied to it: it still shows {}; the next listing decides",
                CachePaths.forLog(row.path),
                CachePaths.forLog(deliveredAt),
            )
        }
        return true
    }

    /** Whether this listing held the delivery at [deliveredAt] back. */
    fun keptBack(deliveredAt: String): Boolean = deliveredAt in keptBack

    private fun changedLocallySince(
        row: SyncEntry,
        since: Long,
    ): Boolean = row.changedBy == "local" && (row.changedAtMs ?: return false) >= since

    private fun foldersAbove(path: String): List<String> =
        generateSequence(path.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }.takeWhile { it.isNotEmpty() }.toList()
}
