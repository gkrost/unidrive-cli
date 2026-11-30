package org.krost.unidrive.hydration

import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1104: the final `parent_gone` refusals as one state for `daemon.status` (`uploads.parent_gone`): a count and
 * the top folders, read from the `upload_refused` column. Each invariant has its own test; if one is removed or loosened, the
 * count a client words ("N files whose cloud folders were deleted") silently drifts from the rows it describes.
 */
class ParentGoneUploadsTest {
    private val stamp = "5|7"

    private fun db() = StateDatabase(TestScratch.directory("ud-parent-gone-uploads").resolve("state.db")).also { it.initialize() }

    private fun row(path: String) =
        SyncEntry(
            path = path, remoteId = null, remoteHash = null, remoteSize = 0, remoteModified = null, localMtime = 5, localSize = 7,
            isFolder = false, isPinned = false, isHydrated = true, lastSynced = Instant.parse("2026-03-28T12:00:00Z"),
        )

    private fun StateDatabase.refuse(folder: String, n: Int, prefix: String = "f") {
        for (i in 1..n) {
            val path = "$folder/$prefix$i.txt"
            upsertEntry(row(path))
            markUploadRefused(path, "$stamp|${Long.MAX_VALUE}|parent_gone: $folder", keepCloudBaseline = true)
        }
    }

    @Test
    fun `566 rows refused under 3 folders are one count and 3 folder entries`() {
        val db = db()
        try {
            db.refuse("/a", 300)
            db.refuse("/b", 200)
            db.refuse("/c", 66)
            val gone = db.parentGoneUploads()
            assertEquals(566, gone.count)
            assertEquals(listOf(ParentGoneFolder("/a", 300), ParentGoneFolder("/b", 200), ParentGoneFolder("/c", 66)), gone.folders)
        } finally {
            db.close()
        }
    }

    @Test
    fun `the folder list is capped at the largest folders and the count still covers every row`() {
        val db = db()
        try {
            for (i in 1..15) db.refuse("/d%02d".format(i), i)
            val gone = db.parentGoneUploads(cap = 10)
            assertEquals((1..15).sum(), gone.count)
            assertEquals(10, gone.folders.size)
            assertEquals("/d15", gone.folders.first().path)
            assertEquals(6, gone.folders.last().count, "the 5 smallest folders fall off")
        } finally {
            db.close()
        }
    }

    @Test
    fun `a row whose refusal a retry cleared is not counted`() {
        val db = db()
        try {
            db.refuse("/a", 3)
            db.clearUploadRefusal("/a/f1.txt")
            assertEquals(ParentGoneUploads(2, listOf(ParentGoneFolder("/a", 2))), db.parentGoneUploads())
        } finally {
            db.close()
        }
    }

    @Test
    fun `a row whose content changed since the refusal is not counted`() {
        val db = db()
        try {
            db.refuse("/a", 3)
            // The row's baseline moved on without a rewrite clearing the refusal: the refusal was for other bytes.
            java.sql.DriverManager.getConnection("jdbc:sqlite:${db.file}").use { c -> c.createStatement().use { it.executeUpdate("UPDATE sync_entries SET local_mtime=99 WHERE path='/a/f1.txt'") } }
            db.upsertEntry(row("/a/f2.txt").copy(localMtime = 6)) // a rewrite clears the refusal itself
            assertEquals(ParentGoneUploads(1, listOf(ParentGoneFolder("/a", 1))), db.parentGoneUploads())
        } finally {
            db.close()
        }
    }

    @Test
    fun `other refusals and no refusals leave the count at zero with no folders`() {
        val db = db()
        try {
            assertEquals(ParentGoneUploads(), db.parentGoneUploads())
            db.upsertEntry(row("/x.txt"))
            db.markUploadRefused("/x.txt", "$stamp|plan_limit", keepCloudBaseline = true)
            db.upsertEntry(row("/y.txt"))
            assertEquals(ParentGoneUploads(), db.parentGoneUploads())
            assertTrue(db.parentGoneUploads().folders.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `a legacy refusal without a deadline counts too`() {
        val db = db()
        try {
            db.upsertEntry(row("/old/a.txt"))
            db.markUploadRefused("/old/a.txt", "$stamp|parent_gone: /old", keepCloudBaseline = true)
            assertEquals(ParentGoneUploads(1, listOf(ParentGoneFolder("/old", 1))), db.parentGoneUploads())
        } finally {
            db.close()
        }
    }
}
