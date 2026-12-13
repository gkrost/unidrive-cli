package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.EntryStatus
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/universal-drive-core#1503 review: a status read on one thread sees the rows as last committed while another thread
 * writes in a transaction, on a WAL state.db where reads have connections of their own. The writer and the status read
 * meet at latches, never at a timer.
 */
class DeadLiveGaugeCommittedViewTest {
    private lateinit var dir: Path
    private lateinit var db: StateDatabase

    // The rows before any batch: /a and /b alive, /d a tombstone.
    private val committed = DeadLiveGauge(live = 2, dead = 1)

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-gauge-committed-view")
        db = StateDatabase(dir.resolve("state.db")).also { it.initialize() }
        assertTrue(db.hasReaders(), "the fixture is a WAL file with readers")
        put("/a")
        put("/b")
        put("/d", EntryStatus.DELETED)
        assertEquals(committed, db.deadLiveGauge())
    }

    @AfterTest
    fun tearDown() {
        runCatching { db.close() }
        dir.toFile().deleteRecursively()
    }

    private fun put(
        path: String,
        status: EntryStatus = EntryStatus.EXISTS,
    ) = db.upsertEntry(
        SyncEntry(
            path = path,
            remoteId = "id-$path",
            remoteHash = "h",
            remoteSize = 1,
            remoteModified = Instant.parse("2026-11-01T00:00:00Z"),
            localMtime = 1,
            localSize = 1,
            isFolder = false,
            isPinned = false,
            isHydrated = false,
            lastSynced = Instant.parse("2026-11-01T00:00:00Z"),
            status = status,
        ),
    )

    /**
     * Another thread opens a manual batch, tombstones /a and writes the tombstone /c (1 live, 3 dead uncommitted), then
     * waits until [during] has run on this thread, and ends the batch with [end]. Returns what the status read said
     * during the batch and after its end.
     */
    private fun aroundOtherThreadsBatch(end: StateDatabase.() -> Unit): Pair<DeadLiveGauge, DeadLiveGauge> {
        val inBatch = CountDownLatch(1)
        val sampled = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val writer =
            thread(name = "batch-writer") {
                try {
                    db.beginBatch()
                    db.markDeleted("/a")
                    put("/c", EntryStatus.DELETED)
                    inBatch.countDown()
                    sampled.await()
                    db.end()
                } catch (t: Throwable) {
                    failure.set(t)
                    inBatch.countDown()
                }
            }
        assertTrue(inBatch.await(30, TimeUnit.SECONDS), "the writer opened its batch")
        val during = db.deadLiveGauge()
        sampled.countDown()
        writer.join()
        failure.get()?.let { throw it }
        return during to db.deadLiveGauge()
    }

    @Test
    fun `a status read during another thread's open batch shows the rows as last committed`() {
        val (during, _) = aroundOtherThreadsBatch { commitBatch() }
        assertEquals(committed, during, "the batch's tombstones are not committed yet")
    }

    @Test
    fun `a status read after another thread's batch rolled back shows the rows as before it`() {
        val (_, after) = aroundOtherThreadsBatch { rollbackBatch() }
        assertEquals(committed, after)
        assertEquals(db.deadLiveGaugeScan(), after)
    }

    @Test
    fun `a status read after another thread's batch committed shows its rows`() {
        val (_, after) = aroundOtherThreadsBatch { commitBatch() }
        assertEquals(DeadLiveGauge(live = 1, dead = 3), after)
        assertEquals(db.deadLiveGaugeScan(), after)
    }

    @Test
    fun `a status read does not wait for another thread's batch block to end`() {
        val entered = CountDownLatch(1)
        val answered = CountDownLatch(1)
        val answeredInside = AtomicReference<Boolean?>()
        val failure = AtomicReference<Throwable?>()
        val writer =
            thread(name = "batch-block") {
                try {
                    db.batch {
                        put("/c", EntryStatus.DELETED)
                        entered.countDown()
                        // The block holds the monitor until the status read below has answered: a read that needs the
                        // monitor cannot answer, and the block ends only when the bound runs out.
                        answeredInside.set(answered.await(10, TimeUnit.SECONDS))
                    }
                } catch (t: Throwable) {
                    failure.set(t)
                    entered.countDown()
                }
            }
        assertTrue(entered.await(30, TimeUnit.SECONDS), "the writer is inside its batch block")
        val during = db.deadLiveGauge()
        answered.countDown()
        writer.join()
        failure.get()?.let { throw it }
        assertEquals(true, answeredInside.get(), "the status read answered while the batch block still held the monitor")
        assertEquals(committed, during)
    }

    @Test
    fun `the writes that take the monitor themselves publish the committed rows too`() {
        db.upsertEntry(
            SyncEntry(
                path = "/new.txt", remoteId = null, remoteHash = null, remoteSize = 0, remoteModified = null, localMtime = 1, localSize = 0,
                isFolder = false, isPinned = false, isHydrated = true, lastSynced = Instant.EPOCH, status = EntryStatus.EXISTS,
            ),
        )
        assertEquals(DeadLiveGauge(live = 3, dead = 1), db.deadLiveGauge())
        val scans = db.committedRows.scans.get()
        assertTrue(db.recordPendingWriteSize("/new.txt", 42))
        assertEquals(DeadLiveGauge(live = 3, dead = 1), db.deadLiveGauge())
        assertTrue(db.movePendingUploadRow("/new.txt", "/moved.txt", null))
        assertEquals(DeadLiveGauge(live = 3, dead = 1), db.deadLiveGauge())
        assertEquals(scans, db.committedRows.scans.get(), "the status reads took the published pair, no count on a reader")
    }

    @Test
    fun `a status read after close answers null`() {
        db.close()
        assertNull(db.deadLiveGaugeOrNull())
    }
}
