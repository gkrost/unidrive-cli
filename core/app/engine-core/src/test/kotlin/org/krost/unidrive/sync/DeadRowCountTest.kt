package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.EntryStatus
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The status reply's gauge costs no table read (gkrost/universal-drive-core#1503): the dead count moves with the writes, and is
 * counted again only after a foreign commit, a rollback, an unaccounted write or [DeadRowCount.MAX_AGE].
 */
class DeadRowCountTest {
    private lateinit var dir: Path
    private lateinit var dbFile: Path
    private lateinit var db: StateDatabase

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-dead-row-count")
        dbFile = dir.resolve("state.db")
        db = StateDatabase(dbFile).also { it.initialize() }
    }

    @AfterTest
    fun tearDown() {
        runCatching { db.close() }
        dir.toFile().deleteRecursively()
    }

    private fun entry(
        path: String,
        status: EntryStatus = EntryStatus.EXISTS,
        id: String = "id-$path",
        lastSynced: Instant = Instant.parse("2026-11-01T00:00:00Z"),
    ) = SyncEntry(
        path = path,
        remoteId = id,
        remoteHash = "h",
        remoteSize = 1,
        remoteModified = Instant.parse("2026-11-01T00:00:00Z"),
        localMtime = 1,
        localSize = 1,
        isFolder = false,
        isPinned = false,
        isHydrated = false,
        lastSynced = lastSynced,
        status = status,
    )

    private fun put(
        path: String,
        status: EntryStatus = EntryStatus.EXISTS,
        id: String = "id-$path",
        lastSynced: Instant = Instant.parse("2026-11-01T00:00:00Z"),
    ) = db.upsertEntry(entry(path, status, id, lastSynced))

    /** The times the tombstones were counted, by the counter or by a status read on a reader ([CommittedRows]). */
    private fun tableReads(of: StateDatabase) = of.deadRows.scans + of.committedRows.scans.get()

    /** What the gauge says is what the table holds, and asking cost no table read. */
    private fun assertExact(
        what: String,
        of: StateDatabase = db,
    ) {
        val exact = of.deadLiveGaugeScan()
        val before = tableReads(of)
        repeat(5) { assertEquals(exact, of.deadLiveGauge(), what) }
        assertTrue(tableReads(of) - before <= 1, "$what: five status reads may count the table once, not five times")
    }

    @Test
    fun `the gauge stays exact across every kind of write and reads no table after them`() {
        assertExact("empty")
        val scansAfterFirst = tableReads(db)
        repeat(6) { put("/a$it") }
        put("/t", EntryStatus.TRASHED)
        put("/d1", EntryStatus.DELETED)
        put("/d2", EntryStatus.DELETED)
        assertExact("inserts")
        assertEquals(scansAfterFirst, tableReads(db), "inserts and tombstones counted themselves")

        put("/d1", EntryStatus.DELETED) // the same tombstone again: REPLACE, still one
        put("/a0", EntryStatus.DELETED) // an alive row replaced by its tombstone
        put("/d2") // a tombstone replaced by an alive row (the file came back)
        assertExact("replacements")
        put("/a1", id = "other") // a new row at the path of an alive one evicts it
        assertExact("eviction")

        db.markDeleted("/a2")
        assertExact("markDeleted")
        assertEquals(listOf("/a3", "/a4"), db.markDeletedChunked(listOf("/a3", "/a4", "/none")))
        assertExact("markDeletedChunked")
        put("/dir/x")
        put("/dir/y")
        put("/dir/z")
        assertEquals(3, db.markDescendantsDeleted("/dir"))
        assertExact("markDescendantsDeleted")
        assertTrue(db.setStatusTrashed("id-/a5"))
        assertExact("trashed")
        db.deleteEntry("/a1")
        assertExact("deleteEntry")
        assertEquals(scansAfterFirst, tableReads(db), "none of the writes above made the table be counted again")
        assertTrue(db.deadLiveGauge().dead >= 5, "the tombstones are there: ${db.deadLiveGauge()}")
    }

    @Test
    fun `a purge takes the purged tombstones off the number`() {
        put("/keep")
        put("/old1", EntryStatus.DELETED, lastSynced = Instant.parse("2020-01-01T00:00:00Z"))
        put("/old2", EntryStatus.DELETED, lastSynced = Instant.parse("2020-01-01T00:00:00Z"))
        put("/young", EntryStatus.DELETED, lastSynced = Instant.now())
        assertExact("before")
        val scans = tableReads(db)
        assertEquals(2, db.purgeTombstones(Instant.parse("2021-01-01T00:00:00Z"), keepMountDeletesSince = Instant.parse("2000-01-01T00:00:00Z")))
        assertExact("after the purge")
        assertEquals(1L, db.deadLiveGauge().dead)
        assertEquals(scans, tableReads(db))
    }

    @Test
    fun `a rolled back batch is counted again, a committed one is not`() {
        put("/a")
        put("/b")
        assertExact("start")
        db.beginBatch()
        put("/c", EntryStatus.DELETED)
        db.markDeleted("/a")
        db.rollbackBatch()
        assertExact("after rollback")
        db.beginBatch()
        db.markDeleted("/a")
        db.commitBatch()
        assertExact("after commit")
        assertEquals(1L, db.deadLiveGauge().dead)
    }

    @Test
    fun `resets leave no tombstones`() {
        put("/a")
        put("/d", EntryStatus.DELETED)
        assertExact("before")
        db.resetKeepingPending()
        assertExact("keeping reset")
        put("/d", EntryStatus.DELETED)
        db.resetAll()
        assertExact("reset")
        assertEquals(DeadLiveGauge(0, 0), db.deadLiveGauge())
    }

    @Test
    fun `another connection's commit makes the number be counted again`() {
        put("/a")
        put("/d", EntryStatus.DELETED)
        assertExact("before")
        val scans = tableReads(db)
        val other = StateDatabase(dbFile).also { it.initialize() }
        try {
            other.upsertEntry(entry("/x", EntryStatus.DELETED))
            other.upsertEntry(entry("/y", EntryStatus.DELETED))
            assertEquals(DeadLiveGauge(1, 3), db.deadLiveGauge())
            assertEquals(scans + 1, tableReads(db), "one count for the foreign commits")
            assertExact("after")
        } finally {
            other.close()
        }
    }

    @Test
    fun `the cached number is counted again when it is old, and not before`() {
        val count = DeadRowCount()
        var table = 5L
        val minute = Duration.ofMinutes(1).toNanos()
        assertEquals(5, count.get(1, 0) { table })
        table = 9
        assertEquals(5, count.get(1, 9 * minute) { table }, "inside the age: the number")
        assertEquals(9, count.get(1, 11 * minute) { table }, "past it: counted")
        count.add(2)
        assertEquals(11, count.get(1, 12 * minute) { table }, "moved by the writes")
        count.forget()
        table = 4
        assertEquals(4, count.get(1, 12 * minute) { table }, "forgotten: counted")
        assertEquals(7, count.get(2, 12 * minute) { 7 }, "another data version: counted")
        assertEquals(3, count.scans - 1, "three counts after the first")
    }

    @Test
    fun `a failed scan consumes no foreign commit, the next ask counts again`() {
        val count = DeadRowCount()
        assertEquals(5, count.get(1, 0) { 5 })
        assertFailsWith<java.sql.SQLException> { count.get(2, 0) { throw java.sql.SQLException("busy") } }
        assertEquals(9, count.get(2, 0) { 9 }, "the foreign commit is still unseen: counted, not the number from before it")
        assertEquals(2, count.scans, "only the scans that returned count")
    }

    @Test
    fun `a scan that fails on a never counted gauge leaves it unknown`() {
        val count = DeadRowCount()
        assertFailsWith<java.sql.SQLException> { count.get(1, 0) { throw java.sql.SQLException("busy") } }
        count.add(3) // a write while unknown moves nothing
        assertEquals(7, count.get(1, 0) { 7 }, "still unknown: counted")
        assertEquals(1, count.scans)
    }

    @Test
    fun `a commit during a successful scan makes the next ask count again`() {
        val count = DeadRowCount()
        var dataVersion = 1L
        assertEquals(5, count.get(dataVersion, 0) { dataVersion = 2; 5 }, "the version passed in was read before the scan")
        assertEquals(6, count.get(dataVersion, 0) { 6 }, "the commit in between shows as another version: counted")
        assertEquals(2, count.scans)
    }

    @Test
    fun `the scan the number falls back to is served by the tombstone index`() {
        val plan =
            java.sql.DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("EXPLAIN QUERY PLAN SELECT COUNT(*) FROM sync_entries WHERE status = 'DELETED'").use { rs ->
                        buildList { while (rs.next()) add(rs.getString("detail")) }
                    }
                }
            }
        assertTrue(plan.any { it.contains("idx_sync_entries_deleted_at") }, "plan: $plan")
    }
}
