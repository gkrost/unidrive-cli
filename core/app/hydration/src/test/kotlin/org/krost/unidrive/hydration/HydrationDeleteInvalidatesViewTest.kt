package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A delete through the daemon (`unidrive rm` on a mounted profile) is no delete the client made itself: the
 * subscribed client learns of it from a view.invalidated for the path, since a provider whose listing lags a trash
 * would otherwise never show the removal.
 *
 * The delete is done when the announcement is made. So the announcement may wait for a subscriber that keeps the event
 * buffer full, the reply may not: the mount has no deadline on a request. The event is still not dropped
 * (gkrost/unidrive-cli#746 finding 8): it goes out when the subscriber moves. The two reply tests are red without that
 * fix; the `guard -` tests pass without it and pin what a reply that waits for nothing must keep.
 */
class HydrationDeleteInvalidatesViewTest {
    @Test
    fun `unlink tells the subscribers the path left the view`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/gone.txt", remoteSize = 5)
        val events = mutableListOf<HydrationEvent>()
        val collector = launch { env.hydration.events.collect { events.add(it) } }
        yield()

        assertTrue(env.hydration.unlink("/gone.txt") is UnlinkResult.Ok)
        yield()

        assertEquals(
            listOf(listOf("/gone.txt")),
            events.filterIsInstance<HydrationEvent.ViewInvalidated>().map { it.paths },
            "events: $events",
        )
        collector.cancel()
    }

    @Test
    fun `rmdir tells the subscribers the folder left the view`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/dir", remoteSize = 0, isFolder = true)
        val events = mutableListOf<HydrationEvent>()
        val collector = launch { env.hydration.events.collect { events.add(it) } }
        yield()

        assertTrue(env.hydration.rmdir("/dir", recursive = true) is RmdirResult.Ok)
        yield()

        assertEquals(
            listOf(listOf("/dir")),
            events.filterIsInstance<HydrationEvent.ViewInvalidated>().map { it.paths },
            "events: $events",
        )
        collector.cancel()
    }

    @Test
    fun `a refused unlink says nothing`() = runTest {
        val env = HydrationTestEnv()
        val events = mutableListOf<HydrationEvent>()
        val collector = launch { env.hydration.events.collect { events.add(it) } }
        yield()

        env.hydration.unlink("/missing.txt")
        yield()

        assertEquals(emptyList(), events.filterIsInstance<HydrationEvent.ViewInvalidated>())
        collector.cancel()
    }

    @Test
    fun `unlink answers a finished delete while a stalled collector keeps the event buffer full`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.stateDb.insertUnhydratedEntry("/gone.txt", remoteSize = 5)
        val stalled = stalledCollector(env)

        val delete = async { env.hydration.unlink("/gone.txt") }
        runCurrent()

        assertTrue(delete.isCompleted, "the reply waits for nothing once the delete is done")
        assertTrue(delete.await() is UnlinkResult.Ok)
        assertEquals(1, stalled.seen.size, "the collector is still stalled: nothing waited for it")
        letGo(stalled)
    }

    @Test
    fun `rmdir answers a finished delete while a stalled collector keeps the event buffer full`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.stateDb.insertUnhydratedEntry("/dir", remoteSize = 0, isFolder = true)
        val stalled = stalledCollector(env)

        val delete = async { env.hydration.rmdir("/dir", recursive = true) }
        runCurrent()

        assertTrue(delete.isCompleted, "the reply waits for nothing once the delete is done")
        assertTrue(delete.await() is RmdirResult.Ok)
        assertEquals(1, stalled.seen.size, "the collector is still stalled: nothing waited for it")
        letGo(stalled)
    }

    @Test
    fun `a refused unlink says nothing while a stalled collector keeps the event buffer full`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        val stalled = stalledCollector(env)

        val delete = async { env.hydration.unlink("/missing.txt") }
        runCurrent()

        assertTrue(delete.isCompleted, "a refusal has nothing to announce and waits for nothing")
        assertFalse(delete.await() is UnlinkResult.Ok)
        assertEquals(1, stalled.seen.size, "nothing was put into the buffer")
        letGo(stalled)
    }

    @Test
    fun `a stop is not held by an announcement that waits for a stalled collector`() = runTest {
        val uploads = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val env = HydrationTestEnv(recoveryUploadScope = uploads)
        env.stateDb.insertUnhydratedEntry("/gone.txt", remoteSize = 5)
        val stalled = stalledCollector(env)

        val delete = async { env.hydration.unlink("/gone.txt") }
        runCurrent()
        val stop = async { env.hydration.shutdownUploads(drainMs = 0) }
        runCurrent()

        assertTrue(delete.isCompleted, "the reply waits for nothing once the delete is done")
        assertTrue(stop.isCompleted, "the stop joins its scope: an announcement waiting for room does not hold it")
        letGo(stalled)
    }

    @Test
    fun `guard - unlink still tells the subscribers the path left the view once a stalled collector moves`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.stateDb.insertUnhydratedEntry("/gone.txt", remoteSize = 5)
        val stalled = stalledCollector(env)

        val delete = async { env.hydration.unlink("/gone.txt") }
        runCurrent()
        letGo(stalled)

        assertTrue(delete.await() is UnlinkResult.Ok)
        assertEquals(listOf("/gone.txt"), announcements(stalled.seen), "events: ${stalled.seen}")
    }

    @Test
    fun `guard - rmdir still tells the subscribers the folder left the view once a stalled collector moves`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.stateDb.insertUnhydratedEntry("/dir", remoteSize = 0, isFolder = true)
        val stalled = stalledCollector(env)

        val delete = async { env.hydration.rmdir("/dir", recursive = true) }
        runCurrent()
        letGo(stalled)

        assertTrue(delete.await() is RmdirResult.Ok)
        assertEquals(listOf("/dir"), announcements(stalled.seen), "events: ${stalled.seen}")
    }

    @Test
    fun `guard - the announcement goes out before the reply when the buffer has room`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.stateDb.insertUnhydratedEntry("/gone.txt", remoteSize = 5)
        val seen = mutableListOf<HydrationEvent>()
        // Unconfined: the collector takes each event as it is emitted, so the list shows what was out before the call returned.
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { env.hydration.events.collect { seen.add(it) } }

        assertTrue(env.hydration.unlink("/gone.txt") is UnlinkResult.Ok)

        assertEquals(listOf("/gone.txt"), announcements(seen), "events: $seen")
        collector.cancel()
    }

    /** A subscribed client stalled inside its first event, with the event buffer full behind it: a collector that waits on a client which does not read. */
    private class StalledCollector(
        val seen: List<HydrationEvent>,
        val gate: CompletableDeferred<Unit>,
        val collector: Job,
    )

    private val filler = HydrationEvent.ViewInvalidated(paths = listOf("/filler"))

    private fun kotlinx.coroutines.test.TestScope.stalledCollector(env: HydrationTestEnv): StalledCollector {
        val seen = mutableListOf<HydrationEvent>()
        val gate = CompletableDeferred<Unit>()
        val collector = launch { env.hydration.events.collect { seen.add(it); gate.await() } }
        runCurrent() // subscribed
        assertTrue(env.hydration.stampingEvents.tryEmit(filler))
        runCurrent() // it took one event and stalled; a collector stalled inside its event leaves one slot free
        var filled = 0
        while (env.hydration.stampingEvents.tryEmit(filler)) filled++
        assertFalse(env.hydration.stampingEvents.tryEmit(filler), "the event buffer is full after $filled events")
        assertEquals(1, seen.size, "the collector took its first event and no more")
        return StalledCollector(seen, gate, collector)
    }

    /** The stalled collector reads on: whatever waited for room goes out. */
    private fun kotlinx.coroutines.test.TestScope.letGo(stalled: StalledCollector) {
        stalled.gate.complete(Unit)
        runCurrent()
        stalled.collector.cancel()
    }

    private fun announcements(seen: List<HydrationEvent>): List<String> =
        seen.filterIsInstance<HydrationEvent.ViewInvalidated>().flatMap { it.paths }.filterNot { it in filler.paths }
}
