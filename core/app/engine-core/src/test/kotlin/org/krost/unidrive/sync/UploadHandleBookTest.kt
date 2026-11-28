package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1085: the client handle records of unfinished uploads are kept in memory and written in batches
 * ([UploadHandleBook]), so a burst of them no longer queues the user's creates and opens on the writer monitor. One test
 * per invariant: (a) the burst does not wait for the monitor, (b) a crash keeps what the next start's replay needs,
 * (c) a refusal mark is still written at once. Real database files; the crash is the first handle never being closed,
 * the next start's view a second connection to the file.
 */
class UploadHandleBookTest {
    private lateinit var dbFile: Path
    private lateinit var db: StateDatabase

    @BeforeTest
    fun setUp() {
        dbFile = TestScratch.directory("unidrive-upload-handle-book").resolve("state.db")
        db = StateDatabase(dbFile).also { it.initialize() }
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    // What a new process sees in the file: the handles of the crashed one are never closed nor flushed by this read.
    private fun handlesOnFile(): Map<String, String> =
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT path, handle_id FROM upload_handles").use { rs ->
                    buildMap { while (rs.next()) put(rs.getString(1), rs.getString(2)) }
                }
            }
        }

    private fun refusalOnFile(path: String): String? =
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.prepareStatement("SELECT upload_refused FROM sync_entries WHERE path=?").apply { setString(1, path) }.use { st ->
                st.executeQuery().use { rs -> rs.takeIf { it.next() }?.getString(1) }
            }
        }

    @Test
    fun `a burst of handle records returns while another write holds the writer monitor`() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread { db.batch { held.countDown(); release.await() } } // a long batch, as in the JFR recordings
        assertTrue(held.await(5, TimeUnit.SECONDS))
        val burst = Executors.newSingleThreadExecutor()
        try {
            // Before #1085 every record waited for the holder: the burst did not end while it held the monitor.
            burst.submit { repeat(BURST) { db.recordUploadHandle("/f$it.txt", "h$it") } }.get(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            holder.join()
            burst.shutdownNow()
        }

        assertEquals(BURST, db.uploadHandles().size)
        val calls = db.holds.snapshot().associate { it.method to it.calls }
        assertNull(calls["recordUploadHandle"], "a record took the writer monitor")
        assertTrue((calls["flushUploadHandles"] ?: 0) < BURST / 10, "the records were not written in batches: $calls")
    }

    @Test
    fun `a crash keeps every handle change made one flush interval before it`() {
        db.recordUploadHandle("/owed.txt", "h1") // an upload still owed: the replay must report under h1
        db.recordUploadHandle("/landed.txt", "h2")
        db.forgetUploadHandle("/landed.txt", "h2") // landed: no replay may report under h2
        db.recordUploadHandle("/resubmitted.txt", "h3")
        db.recordUploadHandle("/resubmitted.txt", "h4")
        db.forgetUploadHandle("/resubmitted.txt", "h3") // the older submission ends: the newer record stays

        // The crash: db is never closed. The changes are on file within the flush interval (with room for a slow machine).
        val expected = mapOf("/owed.txt" to "h1", "/resubmitted.txt" to "h4")
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(UploadHandleBook.FLUSH_DELAY_MS * 20)
        while (handlesOnFile() != expected && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(expected, handlesOnFile())
    }

    @Test
    fun `a refusal mark is on file at once while the handle changes of the same upload wait in memory`() {
        db.upsertEntry(entry("/refused.txt"))
        db.recordUploadHandle("/refused.txt", "h1")

        assertTrue(db.markUploadRefused("/refused.txt", "1|0|Internxt refused the upload (400)"))
        db.forgetUploadHandle("/refused.txt", "h1")

        // No wait and no close: a crash right after the call keeps the mark, so the next start does not upload it again.
        assertEquals("1|0|Internxt refused the upload (400)", refusalOnFile("/refused.txt"))
    }

    private fun entry(path: String) =
        SyncEntry(
            path = path,
            remoteId = null,
            remoteHash = null,
            remoteSize = 0,
            remoteModified = null,
            localMtime = 1,
            localSize = 0,
            isFolder = false,
            isPinned = false,
            isHydrated = true,
            lastSynced = Instant.parse("2026-03-28T12:00:00Z"),
        )

    private companion object {
        const val BURST = 500
    }
}
