package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * gkrost/unidrive-cli#1183 (static audit): how many `DELETED` rows each writer of a tombstone leaves per event, on a synthetic
 * state.db built from the code paths only. The table is keyed by `remote_id`, so a tombstone is one row per cloud id: the same id
 * deleted, restored and deleted again stays one row, and the rows only grow with distinct ids. These tests pin that, and that
 * the paths which swap one id for another at a path (an upload that lands under a new id, a rename) leave no tombstone.
 */
class TombstoneWritersTest {
    private lateinit var dir: Path
    private lateinit var db: StateDatabase
    private val t = Instant.parse("2026-12-01T12:00:00Z")

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-tombstone-writers")
        db = StateDatabase(dir.resolve("state.db")).also { it.initialize() }
    }

    @AfterTest
    fun tearDown() {
        db.close()
        dir.toFile().deleteRecursively()
    }

    private fun row(path: String, id: String, folder: Boolean = false) =
        SyncEntry(
            path = path, remoteId = id, remoteHash = "h", remoteSize = 1, remoteModified = t, localMtime = 1, localSize = 1,
            isFolder = folder, isPinned = false, isHydrated = false, lastSynced = t,
        )

    private fun dead() = db.deadLiveGauge().dead

    @Test
    fun `an upload that lands under a new id replaces the old row and leaves no tombstone`() {
        db.upsertEntry(row("/a.txt", "id-1"))
        repeat(50) { n -> db.upsertEntry(row("/a.txt", "id-${n + 2}")) } // 50 edits, each a new cloud id
        assertEquals(0L, dead())
        assertEquals(1L, db.deadLiveGauge().live)
        assertEquals("id-51", db.getEntry("/a.txt")?.remoteId)
    }

    @Test
    fun `a rename by id moves the row and leaves no tombstone`() {
        db.upsertEntry(row("/a.txt", "id-1"))
        db.renamePrefix("/a.txt", "/b.txt")
        assertEquals(0L, dead())
        assertNull(db.getEntry("/a.txt"))
        assertEquals("id-1", db.getEntry("/b.txt")?.remoteId)
    }

    @Test
    fun `the same id deleted, restored and deleted again stays one tombstone row`() {
        db.upsertEntry(row("/a.txt", "id-1"))
        repeat(20) {
            db.markDeletedChunked(listOf("/a.txt"))
            db.upsertEntry(row("/a.txt", "id-1")) // the cloud lists it again
        }
        db.markDeletedChunked(listOf("/a.txt"))
        assertEquals(1L, dead())
    }

    @Test
    fun `a file delete leaves one tombstone and a folder delete one per row below it`() {
        db.upsertEntry(row("/d", "id-d", folder = true))
        repeat(40) { db.upsertEntry(row("/d/f$it", "id-f$it")) }
        db.upsertEntry(row("/x.txt", "id-x"))
        db.markDeleted("/x.txt", mountDelete = true)
        assertEquals(1L, dead())
        db.markDeleted("/d", mountDelete = true)
        db.markDescendantsDeleted("/d", mountDelete = true)
        assertEquals(1L + 1L + 40L, dead())
    }

    @Test
    fun `a second reap of rows already tombstoned writes nothing`() {
        repeat(10) { db.upsertEntry(row("/f$it", "id-$it")) }
        val paths = (0 until 10).map { "/f$it" }
        assertEquals(10, db.markDeletedChunked(paths).size)
        assertEquals(0, db.markDeletedChunked(paths).size)
        assertEquals(10L, dead())
    }

    @Test
    fun `a delete of a row that never reached the cloud leaves no tombstone`() {
        db.upsertEntry(row("/p.txt", "id-p").copy(remoteId = null))
        db.markDeleted("/p.txt", mountDelete = true)
        assertEquals(0L, dead())
    }
}
