package org.krost.unidrive.sync

import java.sql.Connection

/**
 * The number of `DELETED` rows of `sync_entries`, kept in step with the writes that make or remove one, like the alive count
 * ([StateDatabase.getEntryCount]): `daemon.status` asks for it about every second, and the `COUNT(*) GROUP BY status` it
 * used to run read the whole table each time (about 15 MB of a 23 MB state.db, gkrost/universal-drive-core#1503).
 *
 * Counted by one scan when it is unknown, and again whenever
 *  - another connection committed to the file (`PRAGMA data_version`, which never moves for this connection's own commits),
 *  - a write could not say how many tombstones it made or removed ([forget]; a rolled-back batch is one), or
 *  - the number is older than [MAX_AGE]: a write that was not accounted for can drift it for that long, never longer.
 * Not thread-safe by itself: [StateDatabase] guards it with its monitor, like the alive count.
 */
internal class DeadRowCount {
    private var count = UNKNOWN
    private var version = 0L
    private var countedAtNanos = 0L

    /** How many times the table was counted since this object was made: the scans a test can see, whatever the clock says. */
    internal var scans = 0
        private set

    /** A write made ([delta] > 0) or removed ([delta] < 0) tombstones. */
    fun add(delta: Int) {
        if (count != UNKNOWN) count += delta
    }

    /** The write changed the number by something unknown: the next [get] counts. */
    fun forget() {
        count = UNKNOWN
    }

    /** The table was emptied of tombstones (a reset). */
    fun set(rows: Long) {
        count = rows
    }

    /** The number; from [scan] when it is unknown, was counted under another [dataVersion] or is older than [MAX_AGE]. */
    fun get(
        dataVersion: Long,
        nowNanos: Long,
        scan: () -> Long,
    ): Long {
        if (count == UNKNOWN || dataVersion != version || nowNanos - countedAtNanos > MAX_AGE.toNanos()) {
            val scanned = scan() // a failed scan changes nothing: the next ask still sees the foreign commit
            version = dataVersion // read before the scan: a commit in between shows as another version at the next ask
            scans++
            count = scanned
            countedAtNanos = nowNanos
        }
        return count
    }

    companion object {
        private const val UNKNOWN = -1L

        /** The longest an unaccounted write can leave the number off. */
        val MAX_AGE: java.time.Duration = java.time.Duration.ofMinutes(10)

        /** The count by scan; the partial index on the tombstones' date ([DELETED_ROWS_INDEX]) covers it where it exists. */
        fun scan(c: Connection): Long =
            c.createStatement().use { stmt -> stmt.executeQuery("SELECT COUNT(*) FROM sync_entries WHERE status = 'DELETED'").use { it.next(); it.getLong(1) } }

        /** +1 when a row of status [of] is what [new] is, -1 when it is what [old] was: the change of the number of [of] rows. */
        fun delta(
            of: org.krost.unidrive.sync.model.EntryStatus,
            old: String?,
            new: org.krost.unidrive.sync.model.EntryStatus,
        ): Int = (if (new == of) 1 else 0) - (if (old == of.name) 1 else 0)
    }
}
