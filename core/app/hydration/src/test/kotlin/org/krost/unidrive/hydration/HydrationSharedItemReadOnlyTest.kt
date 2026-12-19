package org.krost.unidrive.hydration

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.krost.unidrive.SharedItemReadOnlyException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/universal-drive-core#1588, the mount's side: a write-back of a file whose row carries a stored `shared:` id is
 * refused by the provider with the `shared_item_read_only` token. It is tried once, not retried, not replayed at a daemon
 * start and not answered with another request when the same bytes are offered again; the cache copy is kept, and the refusal
 * is reported once for those bytes.
 */
class HydrationSharedItemReadOnlyTest {
    private val path = "/Shared/f.txt"

    private fun env(scope: kotlinx.coroutines.CoroutineScope) =
        HydrationTestEnv(
            recoveryUploadScope = scope,
            maxUploadAttempts = 3,
            uploadRetryDelaysMs = listOf(1L, 1L),
            exhaustedRetryDelaysMs = listOf(60_000L, 120_000L),
            failedReplayDelayMs = 0L,
        ).also {
            it.stateDb.insertCreatedRow(path)
            val cache = it.syncEngine.resolveCachePath(path)
            Files.createDirectories(cache.parent)
            Files.writeString(cache, "edited")
        }

    @Test
    fun `a write-back through a shared id is refused once with the shared_item_read_only token and keeps the cache copy`() =
        runTest {
            val env = env(this)
            env.syncEngine.failUploadsWith(1_000, SharedItemReadOnlyException())
            val events = mutableListOf<HydrationEvent>()
            val collector = launch { env.hydration.events.collect { events.add(it) } }
            yield()

            env.hydration.openForWrite("conn1", "h1", path, env.syncEngine.resolveCachePath(path))
            advanceUntilIdle()

            assertEquals(1, env.syncEngine.uploadAttempts(), "a read-only refusal is not retried")
            val failed = events.filterIsInstance<HydrationEvent.Failed>().single()
            assertEquals("shared_item_read_only", failed.error.message)
            assertEquals(false, failed.retryScheduled)
            val completed = events.filterIsInstance<HydrationEvent.Completed>().single { it.handleId == "h1" }
            assertFalse(completed.ok)
            assertEquals("shared_item_read_only", completed.error?.message)
            assertEquals("edited", Files.readString(env.syncEngine.resolveCachePath(path)), "the cache copy is kept")
            assertTrue(env.stateDb.uploadRefusal(path)?.endsWith("|shared_item_read_only") == true, "the row remembers the token: ${env.stateDb.uploadRefusal(path)}")
            collector.cancel()
        }

    @Test
    fun `the refused bytes are not replayed at a daemon start nor sent again when offered once more`() =
        runTest {
            val env = env(this)
            env.syncEngine.failUploadsWith(1_000, SharedItemReadOnlyException())
            env.hydration.openForWrite("conn1", "h1", path, env.syncEngine.resolveCachePath(path))
            advanceUntilIdle()
            val events = mutableListOf<HydrationEvent>()
            val collector = launch { env.hydration.events.collect { events.add(it) } }
            yield()

            assertEquals(0, env.hydration.replayPendingUploads(), "the same bytes are not sent again at a start")
            env.hydration.openForWrite("conn1", "recovery-2", path, env.syncEngine.resolveCachePath(path))
            advanceUntilIdle()

            assertEquals(1, env.syncEngine.uploadAttempts())
            assertEquals("shared_item_read_only", events.filterIsInstance<HydrationEvent.Failed>().single().error.message)
            collector.cancel()
        }

    // The write path stores the refusal with a Long.MAX_VALUE deadline, so the restart test above stays green through the ordinary
    // deadline check alone. This one pins the reason-based rule of [UploadRefusals.earlier]: a stored shared_item_read_only row is final
    // even when its deadline lies in the past; only a user's history.retry asks again, and changed bytes are not answered from it.
    @Test
    fun `a shared_item_read_only row stored with a past deadline is still final and only a user retry asks again`() =
        runTest {
            val env = env(this)
            val cache = env.syncEngine.resolveCachePath(path)
            val stamp = "${Files.getLastModifiedTime(cache).toMillis()}|${Files.size(cache)}"
            assertTrue(env.stateDb.markUploadRefused(path, "$stamp|1|shared_item_read_only"))

            assertEquals("shared_item_read_only", env.hydration.refusedEarlier(path, cache), "an expired deadline does not make it eligible")
            assertNull(env.hydration.refusedEarlier(path, cache, userRetry = true), "history.retry asks the provider again")

            Files.writeString(cache, "edited again")
            assertNull(env.hydration.refusedEarlier(path, cache), "changed bytes are not answered from the refusal of the old ones")
        }
}
