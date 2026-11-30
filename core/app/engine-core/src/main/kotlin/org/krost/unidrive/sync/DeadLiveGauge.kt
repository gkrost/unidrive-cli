package org.krost.unidrive.sync

/**
 * gkrost/unidrive-cli#607: how much of `sync_entries` is tombstone. [live] counts the `EXISTS` rows, [dead] the `DELETED` ones
 * (rows of any other status, such as `TRASHED`, are neither). Accumulation shows here before it looks like the 87% of a
 * database nothing pruned.
 */
data class DeadLiveGauge(
    val live: Long,
    val dead: Long,
) {
    /** Dead rows per live row; null when there is no live row to divide by (an empty state, or nothing but tombstones). */
    val deadPerLive: Double? get() = if (live == 0L) null else dead.toDouble() / live

    /** Dead rows as a share of live + dead, 0.0 for none of either. */
    val deadShare: Double get() = if (live + dead == 0L) 0.0 else dead.toDouble() / (live + dead)
}

/** The gauge of this state.db: one `COUNT(*) GROUP BY status` read, no write. */
fun StateDatabase.deadLiveGauge(): DeadLiveGauge =
    readForReport("deadLiveGauge") { c ->
        c.createStatement().use { stmt ->
            stmt.executeQuery("SELECT status, COUNT(*) FROM sync_entries WHERE status IN ('EXISTS', 'DELETED') GROUP BY status").use { rs ->
                var live = 0L
                var dead = 0L
                while (rs.next()) {
                    when (rs.getString(1)) {
                        "EXISTS" -> live = rs.getLong(2)
                        "DELETED" -> dead = rs.getLong(2)
                    }
                }
                DeadLiveGauge(live, dead)
            }
        }
    }

/** The doctor summary of [this]: counts, and the ratio when there is a live row. */
fun DeadLiveGauge.summary(): String {
    val ratio = deadPerLive?.let { "; %.2f dead per live row (%.0f%% of the rows)".format(java.util.Locale.ROOT, it, deadShare * 100) } ?: ""
    return "state.db rows: $live live, $dead dead (tombstones)$ratio"
}

/** The `daemon.status` member `state_rows`: `{"live":n,"dead":n}`. */
fun DeadLiveGauge.statusJson(): String = """{"live":$live,"dead":$dead}"""

/**
 * [statusJson] of this state.db's gauge for a status reply; null when the read fails (a status reply does not fail over a gauge).
 * Uncached on purpose: a status reply must show the rows as they are now. The scan costs about 0.4 s at 2 million rows (measured).
 */
fun StateDatabase.deadLiveStatusJson(): String? = runCatching { deadLiveGauge().statusJson() }.getOrNull()
