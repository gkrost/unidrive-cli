package org.krost.unidrive.sync

import org.krost.unidrive.engine.RemoteGather
import java.time.Duration
import java.time.Instant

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

/**
 * gkrost/unidrive-cli#607: `doctor` warns from here on. The dead rows outnumber the live ones [DEAD_PER_LIVE_WARN] to 1 and number
 * at least [DEAD_ROWS_WARN]: a small profile with a few hundred tombstones stays OK.
 */
fun DeadLiveGauge.accumulating(): Boolean = dead >= DEAD_ROWS_WARN && dead >= DEAD_PER_LIVE_WARN * live

const val DEAD_PER_LIVE_WARN: Long = 10
const val DEAD_ROWS_WARN: Long = 50_000

/**
 * gkrost/unidrive-cli#607: why the dead rows are still there, by the purge's own rules ([purgeExpiredTombstones]) at [now]:
 * [purgeable] goes at the next purge; [younger] is within the retention (every dated row when the retention is off); [held] is
 * older, but a pending operation names it ([PURGEABLE_TOMBSTONES]); [undated] has no `last_synced` the purge can judge.
 */
data class DeadRowReasons(
    val purgeable: Long,
    val younger: Long,
    val held: Long,
    val undated: Long,
) {
    fun summary(retentionDays: Int): String {
        val kept = if (retentionDays <= 0) "$younger kept (tombstone_retention_days = 0)" else "$younger younger than $retentionDays days"
        return "of the dead: $purgeable purgeable now, $kept, $held held by a pending operation" + if (undated > 0) ", $undated with no date" else ""
    }
}

/** [DeadRowReasons] of this state.db: read-only counts, no write. */
fun StateDatabase.deadRowReasons(
    retentionDays: Int,
    now: Instant = Instant.now(),
): DeadRowReasons =
    readForReport("deadRowReasons") { c ->
        fun count(
            sql: String,
            vararg args: Any,
        ): Long =
            c.prepareStatement(sql).use { stmt ->
                args.forEachIndexed { i, a -> if (a is Int) stmt.setInt(i + 1, a) else stmt.setString(i + 1, a.toString()) }
                stmt.executeQuery().use { it.next(); it.getLong(1) }
            }
        val dated = "SELECT COUNT(*) FROM sync_entries WHERE status = 'DELETED' AND $LAST_SYNCED_IS_DATED"
        val undated = count("SELECT COUNT(*) FROM sync_entries WHERE status = 'DELETED' AND NOT (coalesce(last_synced, '') GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T*')")
        if (retentionDays <= 0) return@readForReport DeadRowReasons(0, count(dated), 0, undated)
        val cutoff = secondsOf(now.minus(Duration.ofDays(retentionDays.toLong())))
        val older = count("$dated AND substr(last_synced, 1, 19) < ?", cutoff)
        // A negative LIMIT is no limit in SQLite: the purge's own selection, counted whole.
        val purgeable = count("SELECT COUNT(*) FROM ($PURGEABLE_TOMBSTONES)", cutoff, secondsOf(now.minus(RemoteGather.LAGGING_LISTING_WINDOW)), -1)
        DeadRowReasons(purgeable, count(dated) - older, older - purgeable, undated)
    }
