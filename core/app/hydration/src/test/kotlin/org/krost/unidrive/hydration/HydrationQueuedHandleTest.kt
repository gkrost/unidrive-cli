package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `queued` names the handle whose upload waits, and the upload's own first `uploading` (bytes_done 0) says it took its
 * slot: a client starts its settle clock there, not at hand-over.
 */
class HydrationQueuedHandleTest {
    private fun writeCache(env: HydrationTestEnv, path: String, content: String) {
        val cache = env.syncEngine.resolveCachePath(path)
        Files.createDirectories(cache.parent)
        Files.writeString(cache, content)
    }

    @Test
    fun `queued carries the handle id and uploading at zero bytes follows when the slot is taken`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        val gate = CompletableDeferred<Unit>()
        env.providerForTest.uploadGate = gate
        env.stateDb.insertCreatedRow("/docs/f.txt")
        writeCache(env, "/docs/f.txt", "0123456789")
        val events = mutableListOf<HydrationEvent>()
        val collector = launch { env.hydration.events.collect { events.add(it) } }
        yield()

        env.hydration.openForWrite("conn1", "h1", "/docs/f.txt", env.syncEngine.resolveCachePath("/docs/f.txt"))
        advanceUntilIdle() // the worker is parked inside the provider transfer: no byte has moved

        val queued = events.filterIsInstance<HydrationEvent.Queued>().first()
        assertEquals("h1", queued.handleId)
        val started = events.filterIsInstance<HydrationEvent.Uploading>().first()
        assertEquals(Triple("h1", 0L, 10L), Triple(started.handleId, started.bytesDone, started.bytesTotal))
        assertTrue(events.indexOf(queued) < events.indexOf(started), "queued comes before the start of the transfer")

        gate.complete(Unit)
        advanceUntilIdle()
        val completed = events.filterIsInstance<HydrationEvent.Completed>().single()
        assertTrue(events.indexOf(started) < events.indexOf(completed))
        collector.cancel()
    }

    @Test
    fun `a queued upload starts its settle clock only when the slot is taken`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        val gate = CompletableDeferred<Unit>()
        env.providerForTest.uploadGate = gate
        for (name in listOf("a", "b")) {
            env.stateDb.insertCreatedRow("/docs/$name.txt")
            writeCache(env, "/docs/$name.txt", "x")
        }
        val events = mutableListOf<HydrationEvent>()
        val collector = launch { env.hydration.events.collect { events.add(it) } }
        yield()

        env.hydration.openForWrite("conn1", "ha", "/docs/a.txt", env.syncEngine.resolveCachePath("/docs/a.txt"))
        env.hydration.openForWrite("conn1", "hb", "/docs/b.txt", env.syncEngine.resolveCachePath("/docs/b.txt"))
        advanceUntilIdle()

        val queuedHandles = events.filterIsInstance<HydrationEvent.Queued>().map { it.handleId }.toSet()
        assertEquals(setOf("ha", "hb"), queuedHandles)
        gate.complete(Unit)
        advanceUntilIdle()
        for (h in listOf("ha", "hb")) {
            val first = events.filterIsInstance<HydrationEvent.Uploading>().first { it.handleId == h }
            assertEquals(0L, first.bytesDone)
        }
        collector.cancel()
    }

    @Test
    fun `queued wire line has the handle id only when there is one`() {
        assertEquals(
            """{"event":"queued","path":"/a","handle_id":"h1"}""",
            serialiseHydrationEvent(HydrationEvent.Queued("/a", "h1")),
        )
        assertEquals("""{"event":"queued","path":"/a"}""", serialiseHydrationEvent(HydrationEvent.Queued("/a")))
        assertNull(HydrationEvent.Queued("/a").handleId)
        assertIs<HydrationEvent>(HydrationEvent.Queued("/a", "h1"))
    }
}
