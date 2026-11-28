package org.krost.unidrive.sync

import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * gkrost/unidrive-cli#1085: the `upload_handles` records (gkrost/unidrive-cli#437) of a [StateDatabase], kept in memory and
 * written in batches.
 *
 * [record] runs on the client's `open_write`, [forget] at an upload's end. Each used to be a write of its own under the
 * database's one writer monitor, so a burst of them (an upload burst, a refusal storm) queued the user's creates and opens
 * behind it: waits of up to 2.2 s in the JFR recordings of the issue. Now they only queue the change and never take the
 * monitor; [flush] writes every queued change, in order, in one transaction under the monitor: [flushDelayMs] after the
 * first change that found no flush scheduled, at [StateDatabase.close] (a daemon's stop), and before the table is read,
 * pruned or consulted by the tombstone purge, so every reader sees the changes made before it.
 *
 * What a crash costs: the changes of its last [flushDelayMs], at most, are not on file. A record lost that way makes the next
 * start's replay of that upload report under the engine's own id (`engine-replay-<n>`, `engine-dirty-<n>`), as for a state.db
 * without the record. The upload itself is replayed all the same: it is owed by its row, never by this record, so nothing is
 * lost or uploaded twice. A forget lost that way leaves the ended upload's record, which the next record of the path replaces
 * and the prune at a start removes once the row is gone: what a forget that failed left before. A batch that cannot be written
 * is logged and kept for the next flush (see [flush]).
 *
 * One flusher thread serves the timed flushes of every database of the process: a timed flush that waits for one database's
 * monitor (a long batch) delays those of the others by as long. Their reads, prunes and closes still flush their own queues.
 */
internal class UploadHandleBook(
    private val db: StateDatabase,
    private val flushDelayMs: Long = FLUSH_DELAY_MS,
) {
    private class Change(
        val path: String,
        val handleId: String,
        val record: Boolean,
    )

    private val queue = ConcurrentLinkedQueue<Change>()
    private val scheduled = AtomicBoolean(false)

    fun record(
        path: String,
        handleId: String,
    ) = enqueue(Change(path, handleId, record = true))

    fun forget(
        path: String,
        handleId: String,
    ) = enqueue(Change(path, handleId, record = false))

    // A change added while a flush is scheduled is taken by it: the flush clears [scheduled] before it takes its snapshot.
    private fun enqueue(change: Change) {
        queue.add(change)
        if (scheduled.compareAndSet(false, true)) flusher.schedule(::flushScheduled, flushDelayMs, TimeUnit.MILLISECONDS)
    }

    private fun flushScheduled() {
        scheduled.set(false)
        flush()
    }

    /**
     * Writes every queued change in one transaction. A change leaves the queue only once a transaction of the flush's own has
     * committed it: a write that fails, or one that joined a transaction of the caller's ([StateDatabase.batch],
     * [StateDatabase.beginBatch]) that may still roll back, keeps it, and the next flush writes it again. Writing changes again
     * is harmless: the queue is written in order, and the same records and forgets written again in the same order leave the
     * table as they left it. A database that is not open (any more) drops the queue: a change made after the close.
     */
    fun flush() {
        if (queue.isEmpty()) return
        var written: List<Change> = emptyList()
        val committed =
            try {
                db.writeUploadHandles { c ->
                    written = queue.toList() // under the monitor: no other flush runs between this snapshot and its commit
                    c.prepareStatement(RECORD_SQL).use { put ->
                        c.prepareStatement(FORGET_SQL).use { del ->
                            for (change in written) {
                                val stmt = if (change.record) put else del
                                stmt.setString(1, change.path)
                                stmt.setString(2, change.handleId)
                                stmt.executeUpdate()
                            }
                        }
                    }
                }
            } catch (e: java.sql.SQLException) {
                log.warn("records of client upload handles not written, kept for the next flush: {}", e.message)
                return
            }
        when (committed) {
            null -> queue.clear()
            true -> written.forEach { queue.remove(it) } // by identity: a change queued since the snapshot stays
            false -> Unit
        }
    }

    // Test seam: how many changes wait in memory.
    internal fun pendingCount(): Int = queue.size

    companion object {
        /** How long a change waits in memory at most before it is written (a crash loses at most this much). */
        const val FLUSH_DELAY_MS = 250L

        private const val RECORD_SQL = "INSERT OR REPLACE INTO upload_handles (path, handle_id) VALUES (?, ?)"

        // Scoped by path and id: a record a newer submission wrote under another id stays.
        private const val FORGET_SQL = "DELETE FROM upload_handles WHERE path=? AND handle_id=?"

        private val log = LoggerFactory.getLogger(UploadHandleBook::class.java)

        // One daemon thread for every database of the process, started at the first change.
        private val flusher: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "state-db-upload-handles").apply { isDaemon = true } }
        }
    }
}
