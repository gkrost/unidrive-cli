package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.EntryStatus
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1452: the one statement that gives a pending row the size of the bytes the client wrote
 * ([recordPendingWriteSize]), shaped like [StateDatabase.markEdited]: `local_size` is the only column it sets, and only an
 * alive, non-folder row whose upload is pending takes it.
 */
class PendingRowSizeTest {
    private fun row(
        path: String,
        remoteId: String?,
        folder: Boolean = false,
        status: EntryStatus = EntryStatus.EXISTS,
    ) = SyncEntry(
        path = path,
        remoteId = remoteId,
        remoteHash = null,
        remoteSize = if (remoteId == null) 0L else 1L,
        remoteModified = null,
        localMtime = 7L,
        localSize = if (remoteId == null) 0L else 1L,
        isFolder = folder,
        isPinned = false,
        isHydrated = !folder,
        lastSynced = Instant.EPOCH,
        status = status,
    )

    private fun database(): StateDatabase = StateDatabase(TestScratch.directory("pending-row-size").resolve("state.db")).also { it.initialize() }

    @Test
    fun `the size of a pending file row is recorded and no other column of the row moves`() {
        val db = database()
        try {
            db.upsertEntry(row("/draft.txt", remoteId = null).copy(lastErrorAt = Instant.parse("2026-01-01T00:00:00Z")))
            val before = assertNotNull(db.getEntry("/draft.txt"))

            assertTrue(db.recordPendingWriteSize("/draft.txt", 123_456L))

            assertEquals(before.copy(localSize = 123_456L), db.getEntry("/draft.txt"))
            assertEquals(StatusAggregates(0, 0, 123_456, 0), db.statusAggregates())
        } finally {
            db.close()
        }
    }

    @Test
    fun `a cloud-backed row keeps its size`() {
        val db = database()
        try {
            db.upsertEntry(row("/doc.txt", remoteId = "id-doc"))
            val before = assertNotNull(db.getEntry("/doc.txt"))

            assertFalse(db.recordPendingWriteSize("/doc.txt", 6L))

            assertEquals(before, db.getEntry("/doc.txt"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `a folder, a tombstone and a path without a row are not stamped`() {
        val db = database()
        try {
            db.upsertEntry(row("/kept", remoteId = null, folder = true))
            db.upsertEntry(row("/gone.bin", remoteId = null, status = EntryStatus.DELETED))

            assertFalse(db.recordPendingWriteSize("/kept", 5L), "a folder has no bytes to size")
            assertFalse(db.recordPendingWriteSize("/gone.bin", 5L), "a tombstone is not alive")
            assertFalse(db.recordPendingWriteSize("/none.bin", 5L), "no row")

            assertEquals(StatusAggregates(0, 0, 0, 0), db.statusAggregates())
        } finally {
            db.close()
        }
    }
}
