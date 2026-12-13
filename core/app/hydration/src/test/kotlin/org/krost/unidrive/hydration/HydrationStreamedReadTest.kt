package org.krost.unidrive.hydration

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1407 stage 3: an `open_read` that asked to stream names the file its download writes (`stream_ready`) as soon as there is
 * one, so the client reads the prefix before the bytes are checked and swapped in; a download that starts over after bytes
 * were visible ends the read `version_changed`. The provider is the one of the progress tests: it writes four of the ten bytes to
 * a staging file of its own and waits.
 */
class HydrationStreamedReadTest {
    private val path = "/q/big.bin"

    private fun env(scope: TestScope, partialBytes: Int = 4): Pair<HydrationTestEnv, MinimalFakeProvider.DownloadStall> {
        val env = HydrationTestEnv(recoveryUploadScope = scope, downloadProgressIntervalMs = 500)
        env.stateDb.insertFolderEntry("/q")
        env.stateDb.insertUnhydratedEntry(path, remoteSize = 10)
        env.syncEngine.seedRemoteContent(path, "0123456789")
        val stall = MinimalFakeProvider.DownloadStall(partialBytes = partialBytes, inProviderStaging = true)
        env.providerForTest.downloadStall = stall
        return env to stall
    }

    private fun TestScope.collect(env: HydrationTestEnv): MutableList<HydrationEvent> {
        val events = CopyOnWriteArrayList<HydrationEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { env.hydration.events.collect { events += it } }
        return events
    }

    private fun TestScope.streamed(env: HydrationTestEnv, handleId: String = "h1") = async { withContext(StreamedRead()) { env.hydration.openForRead("conn1", handleId, path) } }

    @Test
    fun `a streamed read names the file the download writes, once, and the prefix can be read from it`() = runTest {
        val (env, stall) = env(this)
        val events = collect(env)
        val read = streamed(env)
        stall.reached.await()

        advanceTimeBy(100)
        val staging = stall.stagingFile!!
        assertEquals(listOf(HydrationEvent.StreamReady(path, "h1", staging.toString(), size = 10)), events.filterIsInstance<HydrationEvent.StreamReady>(), "$events")
        assertEquals("0123", String(Files.readAllBytes(staging)), "the file holds the prefix, readable while the download runs")

        advanceTimeBy(2_000)
        assertEquals(1, events.count { it is HydrationEvent.StreamReady }, "once per handle, not on every tick: $events")

        stall.gate.complete(Unit)
        assertIs<OpenResult.Ok>(read.await())
        val ready = events.indexOfFirst { it is HydrationEvent.StreamReady }
        val completed = events.indexOfFirst { it is HydrationEvent.Completed && it.ok }
        assertTrue(ready in 0 until completed, "stream_ready comes before the completed of the read: $events")
    }

    @Test
    fun `a read that did not ask to stream gets no stream_ready`() = runTest {
        val (env, stall) = env(this)
        val events = collect(env)
        val read = async { env.hydration.openForRead("conn1", "h1", path) }
        stall.reached.await()

        advanceTimeBy(1_000)
        stall.gate.complete(Unit)

        assertIs<OpenResult.Ok>(read.await())
        assertTrue(events.none { it is HydrationEvent.StreamReady }, "$events")
    }

    @Test
    fun `a read served from the cache sends no stream_ready`() = runTest {
        val (env, stall) = env(this)
        stall.gate.complete(Unit)
        assertIs<OpenResult.Ok>(env.hydration.openForRead("conn1", "h1", path))
        val events = collect(env)

        val warm = streamed(env, "h2")
        advanceTimeBy(1_000)

        assertIs<OpenResult.Ok>(warm.await())
        assertTrue(events.none { it is HydrationEvent.StreamReady }, "$events")
    }

    @Test
    fun `a download that only grows is not a restart`() = runTest {
        val (env, stall) = env(this)
        val events = collect(env)
        val read = streamed(env)
        stall.reached.await()
        advanceTimeBy(100)

        Files.write(stall.stagingFile!!, "456".toByteArray(), StandardOpenOption.APPEND)
        advanceTimeBy(500)
        stall.gate.complete(Unit)

        assertIs<OpenResult.Ok>(read.await())
        assertTrue(events.none { it is HydrationEvent.Failed }, "$events")
    }

    @Test
    fun `a download that starts over after bytes were visible ends the read version_changed`() = runTest {
        val (env, stall) = env(this)
        val events = collect(env)
        val read = streamed(env)
        stall.reached.await()
        advanceTimeBy(100)
        assertEquals(1, events.count { it is HydrationEvent.StreamReady })

        // A provider's retry from zero opens its staging file anew (TRUNCATE_EXISTING): one byte of what may be another version.
        Files.write(stall.stagingFile!!, byteArrayOf(9))
        advanceTimeBy(100)

        assertEquals(OpenResult.Failed(HydrationError.VersionChanged), read.await())
        assertTrue(events.any { it == HydrationEvent.Failed(path, HydrationError.VersionChanged) }, "failed first: $events")
        val completed = events.filterIsInstance<HydrationEvent.Completed>().single()
        assertEquals(HydrationError.VersionChanged, completed.error)
        assertTrue(!completed.ok, "$completed")
        advanceUntilIdle()
    }

    @Test
    fun `a prefix emptied for several polls and rewritten to its old length ends the read version_changed`() = runTest {
        val (env, stall) = env(this)
        val events = collect(env)
        val read = streamed(env)
        stall.reached.await()
        advanceTimeBy(100)
        assertEquals(1, events.count { it is HydrationEvent.StreamReady })
        val staging = stall.stagingFile!!

        // ResumableStaging.answerFor: a 200 to the ranged request empties the partial in place, under the same name.
        Files.write(staging, ByteArray(0))
        advanceTimeBy(10 * STREAM_POLL_MS)
        // The next gathered write brings back exactly the old length, of other bytes: the client may still hold "0123".
        Files.write(staging, "abcd".toByteArray())
        advanceTimeBy(100)
        stall.gate.complete(Unit)

        assertEquals(OpenResult.Failed(HydrationError.VersionChanged), read.await())
        assertTrue(events.any { it == HydrationEvent.Failed(path, HydrationError.VersionChanged) }, "$events")
        assertEquals(HydrationError.VersionChanged, events.filterIsInstance<HydrationEvent.Completed>().single().error, "$events")
        advanceUntilIdle()
    }

    @Test
    fun `a drop the writer signals between two polls ends the read version_changed`() = runTest {
        val (env, stall) = env(this)
        val events = collect(env)
        val read = streamed(env)
        stall.reached.await()
        advanceTimeBy(100)
        assertEquals(1, events.count { it is HydrationEvent.StreamReady })

        // A retry from zero that no poll sees: emptied and refilled to the old length at once. The writer's signal is the only trace.
        Files.write(stall.stagingFile!!, "abcd".toByteArray())
        org.krost.unidrive.http.StagingDrops.dropped(stall.destination!!)
        stall.gate.complete(Unit)

        assertEquals(OpenResult.Failed(HydrationError.VersionChanged), read.await())
        assertEquals(HydrationError.VersionChanged, events.filterIsInstance<HydrationEvent.Completed>().single().error, "$events")
        advanceUntilIdle()
    }

    @Test
    fun `a start over before any byte was visible is not a restart, and a moved file is announced again`() = runTest {
        val (env, stall) = env(this, partialBytes = 0)
        val events = collect(env)
        val read = streamed(env)
        stall.reached.await()
        advanceTimeBy(100)
        val first = stall.stagingFile!!
        assertEquals(1, events.count { it is HydrationEvent.StreamReady }, "the empty file is announced: $events")

        // A retry from zero, before one byte came: a new provider file of another name, then bytes in it.
        val other = first.resolveSibling(first.fileName.toString().removeSuffix(".unidrive-tmp") + ".retry.unidrive-tmp")
        Files.write(other, "01".toByteArray())
        Files.delete(first)
        advanceTimeBy(100)

        val ready = events.filterIsInstance<HydrationEvent.StreamReady>()
        assertEquals(other.toString(), ready.last().stagingPath, "the latest stream_ready is the file to read: $events")
        stall.gate.complete(Unit)
        assertIs<OpenResult.Ok>(read.await())
        assertNull(events.filterIsInstance<HydrationEvent.Failed>().firstOrNull(), "$events")
    }

    @Test
    fun `the wire flag reaches the read and the stream_ready line carries the staging path`() = runTest {
        val (env, stall) = env(this)
        val handler = HydrationIpcHandler(env.hydration)
        val lines = CopyOnWriteArrayList<String>()
        handler.start(backgroundScope) { _, line ->
            lines += line
            true
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { env.hydration.events.collect { handler.dispatchEvent(it) } }
        assertTrue(handler.handle("sub", """{"verb":"hydration.subscribe"}""").contains(""""ok":true"""))

        val reply = handler.handle("conn1", """{"verb":"hydration.open_read","handle_id":"h1","path":"$path","async":true,"stream":true}""")
        assertTrue(reply.contains(""""queued":true"""), reply)
        stall.reached.await()
        advanceTimeBy(100)

        val line = lines.firstOrNull { it.contains(""""event":"stream_ready"""") }
        assertTrue(line != null && line.contains(""""handle_id":"h1"""") && line.contains(""""size":10"""), "$lines")
        stall.gate.complete(Unit)
        // The download ends on a worker thread: step virtual time and give it real time until the subscriber has the completed.
        repeat(300) {
            if (lines.any { it.contains(""""event":"completed"""") }) return@repeat
            advanceTimeBy(50)
            withContext(kotlinx.coroutines.Dispatchers.Default) { kotlinx.coroutines.delay(10) }
        }
        assertTrue(lines.any { it.contains(""""event":"completed"""") && it.contains(""""ok":true""") && it.contains("cache_path") }, "$lines")
    }

    @Test
    fun `stream must be a flag and rides an async read only`() = runTest {
        val (env, _) = env(this)
        val handler = HydrationIpcHandler(env.hydration)
        suspend fun refusal(extra: String) = handler.handle("conn1", """{"verb":"hydration.open_read","handle_id":"h1","path":"$path"$extra}""")

        assertEquals("""{"ok":false,"error":"invalid_stream"}""", refusal(""","async":true,"stream":1""").trim())
        assertEquals("""{"ok":false,"error":"invalid_stream"}""", refusal(""","stream":true""").trim())
        assertEquals("""{"ok":false,"error":"invalid_stream"}""", refusal(""","async":false,"stream":true""").trim())
    }
}
