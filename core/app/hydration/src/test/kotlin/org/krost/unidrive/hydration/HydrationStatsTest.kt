package org.krost.unidrive.hydration

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.krost.unidrive.sync.ACCESS_TIME_PRECISION_MS
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.testing.TestScratch

/**
 * gkrost/unidrive-cli#606: the batching layer between the mount's reads and the `hydration_stats` table. The
 * write-amplification guard (N reads inside one window cost one database write), the placements' kinds, and the
 * sweep that persists the accesses without a caller driving it. Real database files in a scratch folder; the
 * one-write-per-batch shape itself is pinned engine-core-side (`a batch of reported accesses costs one write`,
 * over the database's own monitor-hold count).
 */
class HydrationStatsTest {
    private lateinit var dir: Path
    private lateinit var db: StateDatabase
    private lateinit var scope: CoroutineScope

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-hydration-stats-layer")
        db = StateDatabase(dir.resolve("state.db")).also { it.initialize() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        db.close()
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `n reads within one flush window cost one write`() {
        val stats = HydrationStats(db, scope, flushIntervalMs = 0) // no sweep: the test drives the window

        repeat(20) { i -> stats.access("/r$i.txt") }
        repeat(5) { stats.access("/r0.txt") } // the same path again: the merge keeps the newest stamp

        assertEquals(0, stats.accessBatches, "a read itself never writes")
        stats.flush()

        assertEquals(1, stats.accessBatches, "the whole window drained in one batch")
        assertEquals(20, stats.summary?.paths, "every read path landed")
        assertTrue(stats.summary?.placements == 0L, "reads raise no placement count")

        stats.flush()
        assertEquals(1, stats.accessBatches, "a window with nothing drained writes nothing")
    }

    @Test
    fun `a placement is recorded with its kind`() {
        val stats = HydrationStats(db, scope, flushIntervalMs = 0)

        stats.placement("/a.txt", HydrationStats.PLACED_BY_READ)
        stats.placement("/b.txt", HydrationStats.PLACED_BY_HYDRATE)
        stats.placement("/b.txt", HydrationStats.PLACED_BY_HYDRATE)

        assertNull(stats.summary, "the summary is not read on the placement path; it follows the next flush")
        stats.flush()
        assertEquals(2, stats.summary?.paths)
        assertEquals(3L, stats.summary?.placements)
    }

    @Test
    fun `the sweep persists accesses without a manual flush`() {
        val stats = HydrationStats(db, scope, flushIntervalMs = 100)
        val written = CountDownLatch(1)
        val watcher = Thread {
            while (written.count > 0) {
                if (stats.summary?.paths == 1) written.countDown()
                Thread.sleep(20)
            }
        }.also { it.isDaemon = true; it.start() }

        stats.access("/looped.txt")

        assertTrue(written.await(10, TimeUnit.SECONDS), "the sweep flushed the access without a caller driving it")
        java.sql.DriverManager.getConnection("jdbc:sqlite:${dir.resolve("state.db")}").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT last, last % $ACCESS_TIME_PRECISION_MS FROM hydration_stats").use { rs ->
                    rs.next()
                    assertEquals(0L, rs.getLong(2), "the persisted access time is minute-rounded")
                    assertTrue(rs.getLong(1) > 0)
                }
            }
        }
        watcher.join(1_000)
    }
}
