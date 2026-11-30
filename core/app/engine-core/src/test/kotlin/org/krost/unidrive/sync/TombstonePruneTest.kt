package org.krost.unidrive.sync

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.sync.model.EntryStatus
import org.krost.unidrive.sync.model.RenameIntent
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#607: a running daemon purges expired tombstones, not only its start (P1); the purge seeks the old
 * tombstones by an index (P2); `doctor` can say why the dead rows are still there and warns once they pile up (P3). Real
 * database files in a scratch folder, never a profile's own state.db.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TombstonePruneTest {
    private lateinit var dir: Path
    private lateinit var dbFile: Path
    private lateinit var db: StateDatabase

    private val now: Instant = Instant.parse("2026-11-30T12:00:00Z")
    private val old: Instant = now.minus(Duration.ofDays(45))
    private val recent: Instant = now.minus(Duration.ofDays(3))
    private val day: Long = Duration.ofHours(24).toMillis()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-tombstone-prune")
        dbFile = dir.resolve("state.db")
        db = StateDatabase(dbFile).also { it.initialize() }
    }

    @AfterTest
    fun tearDown() {
        db.close()
        dir.toFile().deleteRecursively()
    }

    private fun tombstone(
        path: String,
        lastSynced: Instant = old,
    ) = db.upsertEntry(
        SyncEntry(
            path = path,
            remoteId = "id-$path",
            remoteHash = "h",
            remoteSize = 1,
            remoteModified = old,
            localMtime = 1,
            localSize = 1,
            isFolder = false,
            isPinned = false,
            isHydrated = false,
            lastSynced = lastSynced,
            status = EntryStatus.DELETED,
        ),
    )

    private fun paths(): List<String> = db.recovery.allEntriesAnyStatus().map { it.path }.sorted()

    @Test
    fun `a running daemon purges expired tombstones once per interval`() =
        runTest {
            tombstone("/first.txt")
            val job = launch { db.purgeTombstonesEvery(30, now = { now }) }

            advanceTimeBy(day - 1)
            runCurrent()
            assertEquals(listOf("/first.txt"), paths(), "not before the interval: the start purged already")
            advanceTimeBy(2)
            runCurrent()
            assertEquals(emptyList(), paths(), "the first interval purges")

            tombstone("/second.txt")
            advanceTimeBy(day)
            runCurrent()
            assertEquals(emptyList(), paths(), "and every interval after it")
            job.cancel()
        }

    @Test
    fun `a running daemon with retention 0 never purges`() =
        runTest {
            tombstone("/kept.txt")
            val job = launch { db.purgeTombstonesEvery(0, now = { now }) }

            advanceTimeBy(10 * day)
            runCurrent()

            assertEquals(listOf("/kept.txt"), paths())
            assertTrue(job.isCompleted, "no loop is kept running for nothing")
        }

    @Test
    fun `a purge on a serving daemon never rewrites the file`() =
        runTest {
            repeat(2_000) { tombstone("/old-$it.txt") }
            val job = launch { db.purgeTombstonesEvery(30, now = { now }) }

            advanceTimeBy(day + 1)
            runCurrent()
            job.cancel()

            assertEquals(emptyList(), paths())
            val free = DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c -> c.createStatement().use { st -> st.executeQuery("PRAGMA freelist_count").use { it.next(); it.getInt(1) } } }
            assertTrue(free > 0, "the freed pages stay in the file (a rewrite would leave none): the next start gives them back")
        }

    @Test
    fun `a purge on a serving daemon keeps every row a pending operation names`() =
        runTest {
            tombstone("/named.txt")
            tombstone("/free.txt")
            db.recordRenameIntent(RenameIntent("/named.txt", "/elsewhere.txt", null, ghost = false))
            val job = launch { db.purgeTombstonesEvery(30, now = { now }) }

            advanceTimeBy(day + 1)
            runCurrent()
            job.cancel()

            assertEquals(listOf("/named.txt"), paths())
        }

    @Test
    fun `the purge selection seeks the deleted-rows index`() {
        val plan =
            DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
                c.prepareStatement("EXPLAIN QUERY PLAN $PURGEABLE_TOMBSTONES").use { stmt ->
                    stmt.setString(1, secondsOf(old))
                    stmt.setString(2, secondsOf(now))
                    stmt.setInt(3, PURGE_CHUNK_ROWS)
                    stmt.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getString("detail") else null }.toList() }
                }
            }

        assertTrue(plan.any { "USING INDEX idx_sync_entries_deleted_at" in it }, "plan: $plan")
    }

    @Test
    fun `the dead rows are split by why they stay`() {
        tombstone("/purgeable.txt")
        tombstone("/younger.txt", lastSynced = recent)
        tombstone("/held.txt")
        tombstone("/undated.txt")
        db.recordRenameIntent(RenameIntent("/held.txt", "/elsewhere.txt", null, ghost = false))
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { it.executeUpdate("UPDATE sync_entries SET last_synced = 'not a date' WHERE path = '/undated.txt'") }
        }

        val reasons = db.deadRowReasons(30, now)

        assertEquals(DeadRowReasons(purgeable = 1, younger = 1, held = 1, undated = 1), reasons)
        assertEquals(1, db.purgeExpiredTombstones(30, now), "the split counts what the purge removes, no more")
        assertEquals(
            "of the dead: 1 purgeable now, 1 younger than 30 days, 1 held by a pending operation, 1 with no date",
            reasons.summary(30),
        )
    }

    @Test
    fun `with retention 0 every dated dead row counts as kept`() {
        tombstone("/a.txt")
        tombstone("/b.txt", lastSynced = recent)

        val reasons = db.deadRowReasons(0, now)

        assertEquals(DeadRowReasons(purgeable = 0, younger = 2, held = 0, undated = 0), reasons)
        assertTrue("2 kept (tombstone_retention_days = 0)" in reasons.summary(0))
    }

    @Test
    fun `the gauge warns past both thresholds, not below either`() {
        assertTrue(DeadLiveGauge(live = 3_424, dead = 369_207).accumulating(), "the reading of 2026-11-30")
        assertFalse(DeadLiveGauge(live = 3, dead = 9_199).accumulating(), "many to one, but few rows")
        assertFalse(DeadLiveGauge(live = 10_000, dead = 60_000).accumulating(), "many rows, but under ten to one")
        assertTrue(DeadLiveGauge(live = 0, dead = DEAD_ROWS_WARN).accumulating(), "nothing alive and the threshold reached")
    }
}
