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
 * ([recordPendingWriteSize]), shaped like [StateDatabase.markEdited]: `local_size` is the only column it sets, only an
 * alive, non-folder row whose upload is pending takes it, and the marks the row carries outside its entry stay.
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

    /** The marks a pending row carries outside its [SyncEntry]: the refusal, the name block, the never-submitted record and the upload handle. */
    private fun StateDatabase.marksOf(path: String) = listOf(uploadRefusal(path), nameBlock(path), neverSubmitted(path), uploadHandleOf(path))

    // An upsert of the row clears the first three of these marks, so a stamp written through upsertEntry would keep the entry and lose them.
    @Test
    fun `the stamp keeps the refusal, the name block, the never-submitted record and the upload handle the row carries`() {
        val db = database()
        try {
            db.upsertEntry(row("/draft.txt", remoteId = null))
            db.markUploadRefused("/draft.txt", "7|0|9000000000000|parent_gone: /dir")
            db.markNameBlocked("/draft.txt", "name_incompatible", "/Draft.TXT", at = Instant.EPOCH)
            assertTrue(db.markNeverSubmitted("/draft.txt"))
            db.recordUploadHandle("/draft.txt", "h1")
            val before = assertNotNull(db.getEntry("/draft.txt"))
            val marks = db.marksOf("/draft.txt")
            assertEquals(
                listOf("7|0|9000000000000|parent_gone: /dir", StateDatabase.NameBlock("name_incompatible", "/Draft.TXT"), true, "h1"),
                marks,
                "precondition: the row carries its marks",
            )

            assertTrue(db.recordPendingWriteSize("/draft.txt", 123_456L))

            assertEquals(before.copy(localSize = 123_456L), db.getEntry("/draft.txt"))
            assertEquals(marks, db.marksOf("/draft.txt"), "the marks outside the entry")
        } finally {
            db.close()
        }
    }

    // `status --pending`, `doctor` and the parent-gone count match a refusal's `<mtime>|<size>` watermark against the row's baseline. A
    // never-uploaded row takes the refused bytes' watermark as its baseline; once the row is stamped for other bytes the refusal is no
    // longer for what the row holds, and the readers that ask [UploadRefusals.holds] count the row as waiting again.
    @Test
    fun `a refusal holds for the bytes it was recorded for until the row is stamped for bytes of another size`() {
        val db = database()
        try {
            db.upsertEntry(row("/draft.txt", remoteId = null))
            db.markUploadRefused("/draft.txt", "7|9|9000000000000|parent_gone: /dir")
            val refused = assertNotNull(db.getEntry("/draft.txt"))
            assertEquals(9L, refused.localSize, "precondition: the baseline is the refused bytes")
            assertTrue(UploadRefusals.holds(db.uploadRefusal("/draft.txt"), refused.localMtime, refused.localSize), "precondition: the refusal holds")
            assertEquals(mapOf("/dir" to 1), db.parentGoneRefusalCounts(), "precondition: the row counts as refused for that folder")

            // The client writes other bytes: the row takes their size, and its time does not move.
            assertTrue(db.recordPendingWriteSize("/draft.txt", 12L))

            val stamped = assertNotNull(db.getEntry("/draft.txt"))
            assertEquals(refused.copy(localSize = 12L), stamped)
            assertEquals("7|9|9000000000000|parent_gone: /dir", db.uploadRefusal("/draft.txt"), "the refusal stays on record")
            assertFalse(UploadRefusals.holds(db.uploadRefusal("/draft.txt"), stamped.localMtime, stamped.localSize), "it was for other bytes")
            assertEquals(emptyMap(), db.parentGoneRefusalCounts())
        } finally {
            db.close()
        }
    }
}
