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
 * (c) a refusal mark is still written at once; and (review of #1109) a change leaves memory only once a transaction of its
 * flush's own committed it, a change after the close is dropped, and the window a crash loses is pinned. Real database
 * files; the crash is the first handle never being closed,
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

    @Test
    fun `changes flushed into a caller's transaction that rolls back are written again by the next flush`() {
        db.recordUploadHandle("/batch.txt", "h1")
        // A read inside the caller's batch flushes into the batch's transaction, which then fails and rolls back.
        runCatching { db.batch { assertEquals("h1", db.uploadHandleOf("/batch.txt")); error("the caller's batch fails") } }
        db.recordUploadHandle("/manual.txt", "h2")
        db.beginBatch()
        assertEquals("h2", db.uploadHandleOf("/manual.txt"))
        db.rollbackBatch()

        // Before the fix the flushes inside the batches drained the queue: both records were gone with the rollbacks.
        assertEquals(mapOf("/batch.txt" to "h1", "/manual.txt" to "h2"), db.uploadHandles())
        assertEquals(mapOf("/batch.txt" to "h1", "/manual.txt" to "h2"), handlesOnFile())
    }

    @Test
    fun `a flush whose write fails keeps its changes for the next flush`() {
        // The write fails midway: after the change was taken, at its statement's execution.
        db.withWriter("test") { c -> c.createStatement().use { it.executeUpdate(REFUSE_INSERTS) } }
        db.recordUploadHandle("/owed.txt", "h1")
        db.uploadHandleBook.flush()
        assertEquals(1, db.uploadHandleBook.pendingCount())

        db.withWriter("test") { c -> c.createStatement().use { it.executeUpdate("DROP TRIGGER refuse_inserts") } }
        db.uploadHandleBook.flush()
        assertEquals(mapOf("/owed.txt" to "h1"), handlesOnFile())
        assertEquals(0, db.uploadHandleBook.pendingCount())
    }

    @Test
    fun `a change made after the close is dropped, not kept for every later flush`() {
        db.close()
        db.recordUploadHandle("/late.txt", "h1")
        db.uploadHandleBook.flush()
        assertEquals(0, db.uploadHandleBook.pendingCount())
    }

    @Test
    fun `a change is not on file before its flush, the window a crash loses`() {
        val book = UploadHandleBook(db, flushDelayMs = TimeUnit.MINUTES.toMillis(10))
        book.record("/owed.txt", "h1")
        Thread.sleep(UploadHandleBook.FLUSH_DELAY_MS * 2)
        assertEquals(emptyMap(), handlesOnFile()) // a crash now loses the record: the replay reports under the engine's id
        book.flush()
        assertEquals(mapOf("/owed.txt" to "h1"), handlesOnFile())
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
        const val REFUSE_INSERTS =
            "CREATE TRIGGER refuse_inserts BEFORE INSERT ON upload_handles BEGIN SELECT RAISE(ABORT, 'refused'); END"
    }
}
