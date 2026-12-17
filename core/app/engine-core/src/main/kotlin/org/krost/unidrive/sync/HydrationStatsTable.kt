package org.krost.unidrive.sync

import java.sql.Statement

/**
 * gkrost/unidrive-cli#606: the hydration and access statistics of the mount's cache, per path, in the profile's
 * state.db — a satellite table beside `sync_entries` (see [createSideTables]), after the OneDrive client's
 * `od_HydrationData` (first and last hydration time, count and type per resource) and `od_ArchiveData_Records`
 * (last reported access time). It is the data-model prerequisite for a cache eviction policy; the telemetry stays
 * out of `sync_entries`' scan width, which this file never touches.
 *
 * Column semantics, mirroring the OneDrive split of hydration events and reported access:
 *  - `path` — the engine's NFC path of the cache entry.
 *  - `first` — when the engine first placed content at the path in the cache (epoch ms).
 *  - `last` — the last reported access (an open, a read serve or a write through the mount; epoch ms, minute
 *    precision). Owned by the access path only: a placement does not move it.
 *  - `count` — how many placements the engine made at the path (reads update nothing of the count).
 *  - `last_type` — the kind of the last placement the engine made (the `PLACED_BY_*` constants below). Empty
 *    for a path only accessed, never placed by this table's writer.
 *
 * A row without an alive `sync_entries` row is stale (the item left by a purge or a reset): the tombstone purge
 * takes the rows of its purged paths with it ([pruneOrphanHydrationStats], called from the purge).
 */
internal const val CREATE_HYDRATION_STATS_TABLE =
    """
    CREATE TABLE IF NOT EXISTS hydration_stats (
        path      TEXT PRIMARY KEY,
        first     INTEGER NOT NULL,
        last      INTEGER NOT NULL,
        count     INTEGER NOT NULL,
        last_type TEXT NOT NULL DEFAULT ''
    ) WITHOUT ROWID
    """

/**
 * Creates the `hydration_stats` table where it is missing ([createSideTables]). Additive like the other side
 * tables: no schema_version bump, an older file simply has no record and gains the empty table at its next open.
 * `WITHOUT ROWID` fits these narrow path-keyed rows (gkrost/unidrive-cli#606; the owner decision dropped it only
 * for `sync_entries`).
 */
internal fun createHydrationStatsTable(stmt: Statement) {
    stmt.executeUpdate(CREATE_HYDRATION_STATS_TABLE)
}

/**
 * The kind a placement names in `last_type`: the download the placement rode in on. Every writer of the
 * table names its placements from here (gkrost/universal-drive-core#1250): the mount front-end's cold read
 * and hydrate verb, the mirror engine's reconcile download, and the hydrate verb of a mirror profile (`get`).
 */
const val PLACED_BY_READ = "read" // a cold open_read's download
const val PLACED_BY_HYDRATE = "hydrate" // the hydrate verb's download, the mount verb or `get`
const val PLACED_BY_SYNC = "sync" // the mirror engine's reconcile download

/** The hydration and access statistics of one cache path, as the table holds them. */
data class HydrationStatsSummary(
    /** How many paths the table has rows for. */
    val paths: Int,
    /** The placements summed over the rows. */
    val placements: Long,
    /** The oldest `first` in the table (epoch ms), 0 when it has no rows. */
    val firstAtMs: Long,
    /** The newest reported access (epoch ms), 0 when it has no rows. */
    val lastAccessAtMs: Long,
)

/**
 * Records a placement the engine made at [path]: content placed in the cache by a download of kind [type]
 * (`read`, `hydrate`). The first placement stamps `first`, every placement raises `count` and moves `last_type`;
 * `last` stays where the access path put it. Blocking database work: the caller picks the dispatcher.
 */
fun StateDatabase.recordHydrationPlacement(
    path: String,
    type: String,
    atMs: Long = System.currentTimeMillis(),
) {
    withWriter("recordHydrationPlacement") { c ->
        c.prepareStatement(
            "INSERT INTO hydration_stats (path, first, last, count, last_type) VALUES (?, ?, ?, 1, ?) " +
                "ON CONFLICT(path) DO UPDATE SET count = count + 1, last_type = excluded.last_type",
        ).use { stmt ->
            stmt.setString(1, path)
            stmt.setLong(2, atMs)
            stmt.setLong(3, atMs)
            stmt.setString(4, type)
            stmt.executeUpdate()
        }
    }
}

/**
 * Reports the accesses of the paths of [times] (path to epoch ms) in one transaction: one write for the whole
 * map, so a caller that batches its reads (the flush of the hydration layer's pending map) costs one write
 * however many paths it names — the write-amplification guard of gkrost/unidrive-cli#606. Times are cut to
 * minute precision, and a reported time never moves a row's `last` back (`max`): a concurrent placement's stamp
 * or an out-of-order report cannot make an access older. A path with no row yet gains one (count 0, no
 * `last_type`: accessed, but never placed since the table exists). Blocking database work: the caller picks the
 * dispatcher.
 */
fun StateDatabase.noteHydrationAccesses(times: Map<String, Long>) {
    if (times.isEmpty()) return
    withWriter("noteHydrationAccesses") { c ->
        c.prepareStatement(
            "INSERT INTO hydration_stats (path, first, last, count, last_type) VALUES (?, ?, ?, 0, '') " +
                "ON CONFLICT(path) DO UPDATE SET last = max(last, excluded.last)",
        ).use { stmt ->
            for ((path, atMs) in times) {
                val minute = atMs - atMs % ACCESS_TIME_PRECISION_MS
                stmt.setString(1, path)
                stmt.setLong(2, minute)
                stmt.setLong(3, minute)
                stmt.executeUpdate()
            }
        }
    }
}

/**
 * Drops every stats row whose path has no `sync_entries` row: the stats of the tombstones the purge just
 * removed (gkrost/unidrive-cli#606), and the orphans a reset left. Returns how many rows went. The purge is the
 * only caller: nothing else removes rows of `sync_entries` behind the stats' paths.
 */
internal fun StateDatabase.pruneOrphanHydrationStats(): Int =
    withWriter("pruneOrphanHydrationStats") { c ->
        c.prepareStatement("DELETE FROM hydration_stats WHERE NOT EXISTS (SELECT 1 FROM sync_entries e WHERE e.path = hydration_stats.path)").use {
            it.executeUpdate()
        }
    }

/**
 * The table as one aggregate, for the `cache` member of the `daemon.status` reply (gkrost/unidrive-cli#606);
 * null while the table has no rows, so a fresh profile's reply carries no member. A full scan of a narrow
 * WITHOUT ROWID table; the hydration layer caches the reading for the status path.
 */
fun StateDatabase.hydrationStatsSummary(): HydrationStatsSummary? =
    readForReport("hydrationStatsSummary") { c ->
        c.prepareStatement("SELECT COUNT(*), COALESCE(SUM(count), 0), COALESCE(MIN(first), 0), COALESCE(MAX(last), 0) FROM hydration_stats").use { stmt ->
            stmt.executeQuery().use { rs ->
                rs.next()
                if (rs.getInt(1) == 0) null
                else HydrationStatsSummary(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getLong(4))
            }
        }
    }

/** The precision the access time is kept at: one minute (gkrost/unidrive-cli#606, the batching window's unit). */
const val ACCESS_TIME_PRECISION_MS: Long = 60_000
