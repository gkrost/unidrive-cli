package org.krost.unidrive.hydration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#445 item 7, review round 3 on [AsyncOpenReads]: the terminal outcome of an async read is one transition
 * (a cancel and the read's completion compete for it under one lock), and the read's own completed is told from an earlier
 * synchronous read's by more than the handle id. The class is driven directly, with the daemon's collector reproduced
 * (every event of the hydration layer goes through [AsyncOpenReads.intercept]; what it does not take reaches the subscriber).
 */
class AsyncOpenReadsRaceTest {
    private val base: Path = TestScratch.directory("ud-async-open-read-race")
    private val db = StateDatabase(base.resolve("state.db")).also { it.initialize() }
    private val uploads = TestUploadScope()
    private val drive = MemProvider()
    private val engine =
        SyncEngine(
            provider = drive,
            db = db,
            syncRoot = Files.createDirectories(base.resolve("root")),
            cacheRoot = base.resolve("cache"),
            cacheKey = "profile",
        )
    private val hydration = HydrationImpl(engine, db, recoveryUploadScope = uploads.scope)
    private val pool = Executors.newFixedThreadPool(4)
    private val scope = CoroutineScope(SupervisorJob() + pool.asCoroutineDispatcher())

    // What reaches the subscriber, in order.
    private val delivered = Channel<HydrationEvent.Completed>(Channel.UNLIMITED)
    private val reads = AsyncOpenReads(hydration) { if (it is HydrationEvent.Completed) delivered.trySend(it) }

    // Every event the collector saw, and a latch that holds the collector at its first event (a slow collector).
    private val seen = java.util.Collections.synchronizedList(mutableListOf<HydrationEvent>())
    private val collectorGo = CountDownLatch(0)

    @AfterTest
    fun close() {
        scope.cancel()
        pool.shutdownNow()
        try {
            uploads.drain()
        } finally {
            db.close()
            base.toFile().deleteRecursively()
        }
    }

    private fun startCollector(go: CountDownLatch = collectorGo) {
        reads.scope = scope
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            hydration.events.collect {
                go.await()
                seen += it
                if (!reads.intercept(it) && it is HydrationEvent.Completed) delivered.trySend(it)
            }
        }
    }

    private suspend fun scan() = MountEngine.over(engine).enumerateRemoteIntoState(false)

    private fun bounded(body: suspend CoroutineScope.() -> Unit) = runBlocking<Unit> { withTimeout(ENVELOPE_MS) { body() } }

    // Every wait below spans the test's own envelope, not a short bound: the waits stand for sequencing (the worker IS at the
    // gate, the outcome IS delivered), and a loaded machine may take a whole envelope to get there — the latches are counted
    // down from the worker's gate and the collector on the test's 4-thread pool, and the cancel gate on the canceller's own
    // thread (#1349: a 10 s bound failed 1 in 6 module runs).
    private suspend fun nextCompleted(): HydrationEvent.Completed = withTimeout(ENVELOPE_MS) { delivered.receive() }

    private fun CountDownLatch.awaitGate() = assertTrue(await(ENVELOPE_MS, TimeUnit.MILLISECONDS), "latch not reached")

    private companion object {
        const val CLIENT = "client"

        /** How long the whole test may run, and how long each wait on a sequencing condition may take within it. */
        const val ENVELOPE_MS = 60_000L
    }

    @Test
    fun `a cancel that lands before the read decides its outcome wins, and the handle it opened is closed`() =
        bounded {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            startCollector()
            val atDecision = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            reads.gate = {
                if (it == "worker:before-decision") {
                    atDecision.countDown()
                    proceed.awaitGate()
                }
            }
            assertTrue(reads.start(CLIENT, "h1", "/a.txt").contains("queued"))
            atDecision.awaitGate()
            assertTrue(hydration.holdsHandles(CLIENT), "the read opened its handle")

            assertTrue(reads.cancel("/a.txt", "h1"), "the read has not decided yet: the cancel wins")
            proceed.countDown()

            val completed = nextCompleted()
            assertFalse(completed.ok, completed.toString())
            assertEquals(HydrationError.Cancelled, completed.error)
            assertNull(completed.served)
            assertFalse(hydration.holdsHandles(CLIENT), "the cancelled read keeps no handle")
        }

    @Test
    fun `a cancel after the read published its outcome is refused and the read stays served`() =
        bounded {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            startCollector()
            val atPublish = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            reads.gate = {
                if (it == "worker:after-decision") {
                    atPublish.countDown()
                    proceed.awaitGate()
                }
            }
            reads.start(CLIENT, "h1", "/a.txt")
            atPublish.awaitGate()

            assertFalse(reads.cancel("/a.txt", "h1"), "the outcome is decided: nothing is left to cancel")
            proceed.countDown()

            val completed = nextCompleted()
            assertTrue(completed.ok, completed.toString())
            assertNotNull(completed.served)
            assertTrue(hydration.holdsHandles(CLIENT), "a served read keeps its handle")
        }

    @Test
    fun `a cancel that checked before the read completed does not report success for a read that was served`() =
        bounded {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            startCollector()
            val inCancel = CountDownLatch(1)
            val readDone = CountDownLatch(1)
            val cancelGate = CountDownLatch(1)
            reads.gate = {
                when (it) {
                    "cancel:before-lock" -> {
                        inCancel.countDown()
                        cancelGate.awaitGate()
                    }
                    "worker:after-decision" -> readDone.countDown()
                }
            }
            reads.start(CLIENT, "h1", "/a.txt")
            var cancelled: Boolean? = null
            // The cancel is entered while the read is still running, then held; the read finishes; then the cancel goes on.
            val canceller = thread { cancelled = reads.cancel("/a.txt", "h1") }
            inCancel.awaitGate()
            readDone.awaitGate()
            cancelGate.countDown()
            canceller.join(ENVELOPE_MS)
            assertFalse(canceller.isAlive, "the cancel answered within the envelope")

            val completed = nextCompleted()
            // One outcome, and the cancel's answer tells which: true only when the read ended cancelled.
            assertEquals(!completed.ok, cancelled, "cancel=$cancelled but completed=$completed")
            assertEquals(completed.ok, hydration.holdsHandles(CLIENT), "the handle follows the outcome")
        }

    @Test
    fun `a synchronous read's completed that is still buffered is delivered when an async read reuses its handle id`() =
        bounded {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            val go = CountDownLatch(1)
            startCollector(go) // the collector is held at its first event: everything below is buffered behind it
            assertTrue(hydration.openForRead(CLIENT, "h1", "/a.txt") is OpenResult.Ok)
            hydration.closeReadHandle(CLIENT, "h1")
            assertTrue(reads.start(CLIENT, "h1", "/a.txt").contains("queued"))
            go.countDown()

            val first = nextCompleted()
            val second = nextCompleted()
            assertNull(first.served, "the synchronous read's own completed is delivered first, as it was sent")
            assertNotNull(second.served, "the async read resolves its own request: $second")
            assertTrue(second.ok)
            val syncCompleted = seen.filterIsInstance<HydrationEvent.Completed>().first()
            assertSame(syncCompleted, first, "the very event of the synchronous read, not an ordinary completed of the async one")
        }
}
