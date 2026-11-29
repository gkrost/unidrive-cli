package org.krost.unidrive.hydration

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.sync.ignore.IgnoreSettings
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * gkrost/unidrive-cli#1080: `daemon.status` re-read every pending row (O(rows): ignore rules, two point queries) on nearly
 * every poll. The reading is now taken when something it depends on has changed, and each test names one invariant:
 * quiet polls cost nothing, and a change is never answered with the old reading.
 */
class UploadSnapshotOnChangeTest {
    private val since = Instant.parse("2026-01-01T00:00:00Z")

    private fun HydrationTestEnv.pendingRow(path: String) {
        stateDb.insertCreatedRow(path, lastSynced = since)
        syncEngine.seedCacheContent(path, "bytes")
    }

    @Test
    fun `repeated status polls with no change rebuild the upload snapshot once`() = runBlocking {
        val env = HydrationTestEnv()
        env.pendingRow("/q/a.txt")
        env.pendingRow("/q/b.txt")

        assertEquals(2, assertNotNull(env.hydration.uploadHealthSnapshot(waitMs = 5_000)).pending)
        // Each poll is further apart than the one second the reading used to be re-taken after.
        repeat(3) {
            delay(1_100)
            assertEquals(2, assertNotNull(env.hydration.uploadHealthSnapshot()).pending)
        }

        assertEquals(1, env.hydration.uploadSnapshotRebuilds.get(), "four polls, nothing changed in between: one reading")
    }

    @Test
    fun `a change to the pending rows is visible in the next status`() = runBlocking {
        val env = HydrationTestEnv()
        env.pendingRow("/q/a.txt")
        assertEquals(1, assertNotNull(env.hydration.uploadHealthSnapshot(waitMs = 5_000)).pending)

        env.pendingRow("/q/b.txt")
        assertEquals(2, assertNotNull(env.hydration.uploadHealthSnapshot()).pending, "a row enqueued")

        env.stateDb.markUploadFailed("/q/a.txt", since.plusSeconds(1))
        val failed = assertNotNull(env.hydration.uploadHealthSnapshot())
        assertEquals(1, failed.failed, "a row whose upload failed")
        assertEquals(2, failed.pending)

        env.stateDb.deleteRow("/q/b.txt")
        assertEquals(1, assertNotNull(env.hydration.uploadHealthSnapshot()).pending, "a row finished")
    }

    @Test
    fun `an edit of a rule file is visible in the next status`() = runBlocking {
        val env = HydrationTestEnv(ignore = IgnoreSettings())
        env.stateDb.insertFolderEntry("/proj")
        env.stateDb.insertFolderEntry("/proj/build")
        env.syncEngine.seedCacheContent("/proj/.unidrive.ignore", "build/\n")
        env.pendingRow("/proj/build/out.bin")
        env.pendingRow("/proj/src.txt")
        assertEquals(1, assertNotNull(env.hydration.uploadHealthSnapshot(waitMs = 5_000)).pending, "the rule keeps build/ local")

        Files.writeString(env.syncEngine.resolveCachePath("/proj/.unidrive.ignore"), "# nothing ignored\n")
        env.hydration.mount.ignoreRuleFileWritten("/proj/.unidrive.ignore")

        assertEquals(2, assertNotNull(env.hydration.uploadHealthSnapshot()).pending, "the folder is uploadable again")
    }

    // gkrost/unidrive-cli#1080, review of #1120: the path a running daemon takes every 5 s — a revalidation that finds the
    // rule files unchanged — must not move the rules' generation, or the reading is rebuilt once per revalidation after all.
    @Test
    fun `a revalidation that finds the rule files unchanged rebuilds nothing`() = runBlocking {
        val env = HydrationTestEnv(ignore = IgnoreSettings())
        env.pendingRow("/q/a.txt")
        assertEquals(1, assertNotNull(env.hydration.uploadHealthSnapshot(waitMs = 5_000)).pending)
        assertEquals(1, env.hydration.uploadSnapshotRebuilds.get(), "one reading so far")

        // The harness's own first-poll settling (async queue and state work right after the first reading) lands with this
        // poll: the invariant under test is the revalidation, so the count is taken again before it and kept.
        assertNotNull(env.hydration.uploadHealthSnapshot())
        val before = env.hydration.uploadSnapshotRebuilds.get()

        // The revalidation path: the guard's ignore check probes every rule file again (no pause is attached, so pauseEnded
        // is exactly that revalidation — the probe a running daemon's ignore check runs every 5 s).
        env.hydration.mount.guard.pauseEnded()
        assertEquals(1, assertNotNull(env.hydration.uploadHealthSnapshot()).pending)
        assertEquals(before, env.hydration.uploadSnapshotRebuilds.get(), "an unchanged revalidation is not a change")
    }

    @Test
    fun `the cloud-only count follows an eviction pass, not every row change`() = runBlocking {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/c/a.bin", 1)
        env.stateDb.insertUnhydratedEntry("/c/b.bin", 1)
        assertEquals(2, assertNotNull(env.hydration.uploadHealthSnapshot(waitMs = 5_000)).cloudOnly)

        env.stateDb.deleteRow("/c/a.bin")
        env.pendingRow("/q/a.txt")
        val after = assertNotNull(env.hydration.uploadHealthSnapshot())
        assertEquals(1, after.pending, "the pending part is current")
        assertEquals(2, after.cloudOnly, "the cloud-only count is carried over until an enumeration or an eviction")

        env.hydration.evictCache()
        assertEquals(1, assertNotNull(env.hydration.uploadHealthSnapshot()).cloudOnly, "an eviction pass counts again")
    }
}
