package org.krost.unidrive.sync

import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/**
 * gkrost/universal-drive-core#1250, owner decision 2026-12-10: the table now has two writer populations —
 * the daemon's (the mount's per-placement writes beside its batched access sweep) and a one-shot command's
 * (a sync pass's placements and access reports). A real daemon and a real one-shot never share the profile
 * lock, but the profile's state.db sees unlocked multi-process writers all the same (`quota`'s cacheQuota
 * opens its own connection beside the daemon, in WAL). So the check runs at the state.db level: two
 * [StateDatabase] instances, two connections on one file, the daemon's sweep beside the one-shot's batch,
 * interleaved on real threads. Whatever the interleaving, every write must land and the columns' semantics
 * must survive: `count` sums all writers' placements, `first` never moves, `last` is the maximum ever
 * reported, minute-rounded, and the file stays a valid SQLite database.
 */
class HydrationStatsTwoWritersTest {
    private lateinit var dir: Path
    private lateinit var dbFile: Path

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-hydration-stats-two-writers")
        dbFile = dir.resolve("state.db")
    }

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `two writers - a daemon and a one-shot - do not corrupt the table`() {
        val t0 = 1_765_000_000_000L // the seed placement's stamp, like the table test's fixed clock
        val daemon = StateDatabase(dbFile).also { it.initialize() }
        daemon.recordHydrationPlacement("/shared.txt", "read", atMs = t0)
        // The second writer opens its own connection on the same file while the daemon's is open,
        // the way an unlocked CLI writer (quota's cacheQuota) meets the daemon in WAL today.
        val oneShot = StateDatabase(dbFile).also { it.initialize() }

        val t = System.currentTimeMillis()
        val daemonPlacements = 60
        val oneShotPaths = (0 until 50).map { "/r$it.txt" }
        val oneShotEarly = t - 3_000 // an out-of-order report: never moves a row's last back
        val oneShotLate = t + 7_000

        val daemonThread = Thread {
            // The daemon's sweep: one write per placement, the accesses batched as its flush window drains.
            repeat(daemonPlacements) { i ->
                daemon.recordHydrationPlacement("/daemon.txt", "sync", atMs = t + i)
                if (i % 10 == 0) daemon.noteHydrationAccesses(mapOf("/daemon.txt" to t + i, "/shared.txt" to t + i))
            }
        }
        val oneShotThread = Thread {
            // The one-shot's batch: its accesses go in whole-map transactions, its own placement beside them.
            oneShot.noteHydrationAccesses(oneShotPaths.associate { it to oneShotEarly } + ("/shared.txt" to oneShotEarly))
            oneShot.recordHydrationPlacement("/oneshot.txt", "hydrate", atMs = t + 100)
            oneShot.noteHydrationAccesses(oneShotPaths.associate { it to oneShotLate })
        }
        daemonThread.start()
        oneShotThread.start()
        daemonThread.join(30_000)
        oneShotThread.join(30_000)
        assertTrue(!daemonThread.isAlive && !oneShotThread.isAlive, "both writers finished their interleaving")

        val summary = daemon.hydrationStatsSummary()
        assertEquals(53, summary?.paths, "every path of both writers landed: 50 one-shot + daemon + one-shot + shared")
        assertEquals(
            1 + daemonPlacements + 1L,
            summary?.placements,
            "the count sums the placements of both writers",
        )
        val minute = { ms: Long -> ms - ms % ACCESS_TIME_PRECISION_MS }
        val daemonRow = daemonStatsRow("/daemon.txt")
        assertEquals(daemonPlacements.toLong(), daemonRow.count, "every placement of the daemon landed")
        assertEquals(t, daemonRow.first, "first stamps the first placement, later ones never move it")
        // The store's rule: the row-creating placement seeds `last` with its raw stamp, placements never move it,
        // and only access reports raise it (minute-rounded, max). Here no report rose past the first stamp.
        assertEquals(maxOf(t, minute(t + 50)), daemonRow.last, "last is the seed stamp, raised only by accesses")
        val sharedRow = daemonStatsRow("/shared.txt")
        assertEquals(1L, sharedRow.count, "a placement of one writer is not raised by the other writer's accesses")
        assertEquals(
            maxOf(minute(t + 50), minute(oneShotEarly)),
            sharedRow.last,
            "the one-shot's out-of-order report did not move the daemon's newer stamp back",
        )
        assertEquals("hydrate", daemonStatsRow("/oneshot.txt").lastType, "the one-shot's placement names its kind")
        assertTrue(daemonStatsRow("/r7.txt").last == minute(oneShotLate), "a batched path keeps its newest report")
        assertTrue(daemonStatsRow("/r7.txt").count == 0L, "a path only accessed carries no placement count")

        daemon.close()
        oneShot.close()
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("PRAGMA quick_check").use { rs ->
                    rs.next()
                    assertEquals("ok", rs.getString(1), "the file survived the interleaving as a valid database")
                }
            }
        }
    }

    private fun daemonStatsRow(path: String): StatsRow {
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.prepareStatement("SELECT count, last_type, first, last FROM hydration_stats WHERE path = ?").use { stmt ->
                stmt.setString(1, path)
                stmt.executeQuery().use { rs ->
                    rs.next()
                    return StatsRow(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4))
                }
            }
        }
    }

    private data class StatsRow(
        val count: Long,
        val lastType: String,
        val first: Long,
        val last: Long,
    )
}
