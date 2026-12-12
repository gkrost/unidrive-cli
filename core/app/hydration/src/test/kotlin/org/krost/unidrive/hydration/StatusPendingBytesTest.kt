package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.StatusAggregates
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1452: `status` shows as PENDING the "bytes present locally but not yet uploaded"
 * ([StateDatabase.statusAggregates]). The mount makes the row of a new file with a `local_size` of 0, and until its upload
 * wrote the row back nothing told the row the size, so a 500 MiB file showed as 0 B for the whole upload. The row takes the
 * copy's size when the write is admitted (open_write), and again before the first attempt of every run of it: the start's
 * replay and the retry rounds submit a never-uploaded row without passing an open_write. An upload is held inside the
 * provider by the fake's gate while the row is read, and the stall watchdog is off (as in [HydrationTestEnv]): with it on,
 * virtual time fails the held upload as stalled.
 */
class StatusPendingBytesTest {
    private class Env(
        val provider: MemProvider,
        val db: StateDatabase,
        val engine: SyncEngine,
        val mount: MountEngine,
    )

    private fun env(): Env {
        val provider = MemProvider()
        val db = StateDatabase(TestScratch.directory("ud-1452-db").resolve("state.db"), inMemory = true).also { it.initialize() }
        val engine =
            SyncEngine(
                provider = provider,
                db = db,
                syncRoot = TestScratch.directory("ud-1452-root"),
                cacheRoot = TestScratch.directory("ud-1452-cache"),
            )
        return Env(provider, db, engine, MountEngine.over(engine))
    }

    private fun Env.hydration(scope: TestScope): HydrationImpl =
        HydrationImpl(engine, db, recoveryUploadScope = scope, uploadStallTimeoutMs = 0)

    private fun bytesOf(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    /** A new file the client created through the mount, wrote and closed: the create's row (no size) and the copy with [bytes]. */
    private suspend fun createdAndWritten(hydration: HydrationImpl, path: String, bytes: ByteArray): Path {
        val created = assertIs<CreateResult.Ok>(hydration.create("conn", "h-c", path))
        Files.write(created.cachePath, bytes)
        hydration.closeHandle("conn", "h-c")
        return created.cachePath
    }

    /** A new file written through the mount and handed over for its upload: create, the client's write and close, then open_write. */
    private suspend fun TestScope.writeThroughTheMount(hydration: HydrationImpl, path: String, bytes: ByteArray): Path {
        val cachePath = createdAndWritten(hydration, path, bytes)
        handOver(hydration, path, cachePath)
        return cachePath
    }

    /** The co-daemon's open_write and close_handle of a written file. */
    private suspend fun handOver(hydration: HydrationImpl, path: String, cachePath: Path, handleId: String = "h-w") {
        val opened = hydration.openForWrite("conn", handleId, path, cachePath, baseEtag = null)
        assertTrue(opened is OpenResult.Ok, "the write is admitted: $opened")
        hydration.closeHandle("conn", handleId)
    }

    // Read before the test dispatcher runs anything the open submitted: the row must already carry the size.
    private fun admittedBytes(hydration: HydrationImpl, env: Env, path: String, bytes: ByteArray) {
        assertTrue(hydration.hasUploadSlot(path), "precondition: the upload is submitted and waits for its turn")
        assertEquals(0, hydration.uploadHealth().inFlight, "precondition: no transfer has begun")
        assertEquals(bytes.size.toLong(), env.db.statusAggregates().pendingBytes, "the row at admission")
    }

    @Test
    fun `an upload submitted through the mount counts its bytes as pending from the moment the write is admitted`() =
        runTest {
            val env = env()
            val hydration = env.hydration(this)
            val bytes = bytesOf(123_456)
            val cachePath = createdAndWritten(hydration, "/big.bin", bytes)
            assertEquals(0L, env.db.statusAggregates().pendingBytes, "precondition: the create's row has no size")

            val opened = hydration.openForWrite("conn", "h-w", "/big.bin", cachePath, baseEtag = null)

            assertTrue(opened is OpenResult.Ok, "the write is admitted: $opened")
            admittedBytes(hydration, env, "/big.bin", bytes)
        }

    @Test
    fun `a recovery open for write counts the row's bytes as pending from the moment it is admitted`() =
        runTest {
            val env = env()
            val hydration = env.hydration(this)
            val bytes = bytesOf(123_456)
            val cachePath = createdAndWritten(hydration, "/big.bin", bytes)

            // The co-daemon's cache scanner replays a written file under a recovery handle, before the mount goes live.
            val opened = hydration.openForWrite("conn", "recovery-1", "/big.bin", cachePath, baseEtag = null)

            assertTrue(opened is OpenResult.Ok, "the recovery open is admitted: $opened")
            admittedBytes(hydration, env, "/big.bin", bytes)
        }

    @Test
    fun `an upload the engine replays at its start counts the row's bytes as pending while it is in flight`() =
        runTest {
            val env = env()
            // A file written through the mount whose open_write never reached the daemon: its row is the create's, without a size.
            val bytes = bytesOf(123_456)
            createdAndWritten(env.hydration(this), "/big.bin", bytes)
            assertEquals(0L, assertNotNull(env.db.getEntry("/big.bin")).localSize, "precondition: the row carries no size")
            // The daemon starts again and drains the backlog with no client connected.
            val restarted = env.hydration(this)
            val gate = CompletableDeferred<Unit>().also { env.provider.uploadGate = it }

            assertEquals(1, restarted.replayPendingUploads())
            advanceUntilIdle()
            assertEquals(1, restarted.uploadHealth().inFlight, "precondition: the replayed upload is inside the provider")

            val row = assertNotNull(env.db.getEntry("/big.bin"))
            assertEquals(
                bytes.size.toLong(),
                env.db.statusAggregates().pendingBytes,
                "the row while the replayed upload runs: isHydrated=${row.isHydrated} localSize=${row.localSize} remoteId=${row.remoteId}",
            )

            gate.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `an upload submitted through the mount counts its bytes as pending while it is in flight`() =
        runTest {
            val env = env()
            val hydration = env.hydration(this)
            val gate = CompletableDeferred<Unit>().also { env.provider.uploadGate = it }
            val bytes = bytesOf(123_456)
            writeThroughTheMount(hydration, "/big.bin", bytes)
            advanceUntilIdle()
            assertEquals(1, hydration.uploadHealth().inFlight, "precondition: the upload is inside the provider, held by the gate")

            val row = assertNotNull(env.db.getEntry("/big.bin"))
            assertEquals(
                bytes.size.toLong(),
                env.db.statusAggregates().pendingBytes,
                "the row while its upload runs: isHydrated=${row.isHydrated} localSize=${row.localSize} remoteId=${row.remoteId}",
            )

            gate.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `a landed upload leaves its bytes in sync and none pending`() =
        runTest {
            val env = env()
            val hydration = env.hydration(this)
            val bytes = bytesOf(123_456)
            writeThroughTheMount(hydration, "/big.bin", bytes)
            advanceUntilIdle()
            assertEquals(0, hydration.uploadHealth().inFlight, "precondition: the upload is over")

            assertEquals(StatusAggregates(0, bytes.size.toLong(), 0, bytes.size.toLong()), env.db.statusAggregates())
        }

    @Test
    fun `the upload that lands records its own pre-transfer size over a size stamped for newer bytes`() =
        runTest {
            val env = env()
            val hydration = env.hydration(this)
            val firstGate = CompletableDeferred<Unit>().also { env.provider.uploadGate = it }
            val cachePath = writeThroughTheMount(hydration, "/big.bin", bytesOf(1_000))
            advanceUntilIdle()
            assertEquals(1, hydration.uploadHealth().inFlight, "precondition: the first upload is inside the provider")
            // A second write while that upload is in flight. The upload of the second open_write queues behind the path and
            // parks on the gate set here; the first upload holds the gate it read.
            val secondGate = CompletableDeferred<Unit>().also { env.provider.uploadGate = it }
            Files.write(cachePath, bytesOf(2_000))
            handOver(hydration, "/big.bin", cachePath, handleId = "h-w2")
            advanceUntilIdle()
            assertEquals(2_000L, env.db.getEntry("/big.bin")?.localSize, "precondition: the second open stamped the newer bytes")

            firstGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(1, hydration.uploadHealth().inFlight, "precondition: the first upload is over, the second is inside the provider")

            // The fake reads the copy when the gate lets it through, so the provider stored the newer bytes (the row keeps that
            // edit owed with its edit base). The row's own size is still the stat the upload took before its transfer.
            val row = assertNotNull(env.db.getEntry("/big.bin"))
            assertEquals(2_000L, row.remoteSize, "precondition: the provider stored the newer bytes")
            assertEquals(1_000L, row.localSize, "the first upload records the size it stat'ed before its transfer")
            assertEquals(StatusAggregates(0, 2_000, 0, 1_000), env.db.statusAggregates())

            secondGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(2_000L, env.db.getEntry("/big.bin")?.localSize, "the second upload brings the row to the newer bytes")
            assertEquals(StatusAggregates(0, 2_000, 0, 2_000), env.db.statusAggregates())
        }

    @Test
    fun `an open for write whose cache copy is missing is admitted and stamps no size`() =
        runTest {
            val env = env()
            val hydration = env.hydration(this)
            val created = assertIs<CreateResult.Ok>(hydration.create("conn", "h-c", "/draft.txt"))
            Files.deleteIfExists(created.cachePath)
            hydration.closeHandle("conn", "h-c")

            val opened = hydration.openForWrite("conn", "h-w", "/draft.txt", created.cachePath, baseEtag = null)

            assertTrue(opened is OpenResult.Ok, "nothing to size must not fail the open: $opened")
            advanceUntilIdle()
            assertEquals(0L, assertNotNull(env.db.getEntry("/draft.txt")).localSize, "no copy, no size: the create-time 0 stays")
            assertEquals(0L, env.db.statusAggregates().pendingBytes)
        }

    @Test
    fun `an edit of a cloud-backed file is not stamped while its upload is in flight`() =
        runTest {
            val env = env()
            env.provider.seed("/doc.txt", "x".toByteArray())
            env.mount.enumerateRemoteIntoState(reset = false)
            val hydration = env.hydration(this)
            val read = assertIs<OpenResult.Ok>(hydration.openForRead("conn", "h-r", "/doc.txt"))
            hydration.closeHandle("conn", "h-r")
            val before = assertNotNull(env.db.getEntry("/doc.txt"))
            assertEquals(1L, before.localSize, "precondition: the row's baseline is the cloud copy it holds")
            val gate = CompletableDeferred<Unit>().also { env.provider.uploadGate = it }
            Files.write(read.cachePath, "edited".toByteArray())

            handOver(hydration, "/doc.txt", read.cachePath)
            advanceUntilIdle()
            assertEquals(1, hydration.uploadHealth().inFlight, "precondition: the edit's upload is inside the provider")

            assertEquals(before.copy(editBase = before.writeToken), env.db.getEntry("/doc.txt"), "only the edit base is noted")
            assertEquals(StatusAggregates(0, 1, 0, 1), env.db.statusAggregates(), "the edit is neither pending nor added to the in-sync bytes")

            gate.complete(Unit)
            advanceUntilIdle()
        }
}
