package org.krost.unidrive.sync

/**
 * gkrost/unidrive-cli#1080: what changed in state.db, as one comparable value. [changes] counts the rows this connection
 * has written (SQLite's `total_changes()`), [dataVersion] the commits other connections made (`PRAGMA data_version`, which
 * never moves for this connection's own commits): together they differ after any write by anyone.
 */
data class StateChangeStamp(
    val changes: Long,
    val dataVersion: Long,
)

/**
 * The stamp now, or null while another thread's manual batch is open: its uncommitted rows already count in [StateChangeStamp.changes]
 * but a reader does not see them yet, and the commit would not move the number again, so no stamp taken then may stand for "unchanged".
 * Takes the monitor like every write does, so it waits behind a save in progress: ask it from a background job.
 */
fun StateDatabase.changeStamp(): StateChangeStamp? =
    synchronized(this) {
        if (batchOwner != null) {
            null
        } else {
            conn.createStatement().use { stmt ->
                val changes = stmt.executeQuery("SELECT total_changes()").use { rs -> rs.next(); rs.getLong(1) }
                val version = stmt.executeQuery("PRAGMA data_version").use { rs -> rs.next(); rs.getLong(1) }
                StateChangeStamp(changes, version)
            }
        }
    }
