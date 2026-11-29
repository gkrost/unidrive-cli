package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.engine.RemoteShrinkTripped
import org.krost.unidrive.engine.RemoteShrinkTrippedException
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#267: the remote-shrink and the empty-sync_root guards reach the caller as typed outcomes, the engine's
 * text names no CLI flag, and a dry run reports them through [ProgressReporter.onSafeguard]. If these are loosened, the
 * engine is back to carrying `--force-delete` and `--reset` in its exceptions.
 */
class GuardTrippedTest : DeleteSafeguardFixture() {
    private class Trips : ProgressReporter by ProgressReporter.Silent {
        val shrink = mutableListOf<RemoteShrinkTripped>()
        val emptyRoot = mutableListOf<EmptySyncRootTripped>()
        val warnings = mutableListOf<String>()

        override fun onWarning(message: String) {
            warnings += message
        }

        override fun onSafeguard(trip: RemoteShrinkTripped) {
            shrink += trip
        }

        override fun onSafeguard(trip: EmptySyncRootTripped) {
            emptyRoot += trip
        }
    }

    private fun assertNoFlagText(message: String?) {
        assertNotNull(message)
        for (flag in listOf("--force-delete", "--reset", "--download-only", "--")) {
            assertFalse(flag in message, "the engine's text must not name $flag: $message")
        }
    }

    // --- remote-shrink guard ---------------------------------------------------------------------------------------

    private fun shrunkRemote(reporter: ProgressReporter): Pair<SyncEngine, RemoteShrinkGuardTest.ShrinkFakeProvider> {
        val shrinkProvider = RemoteShrinkGuardTest.ShrinkFakeProvider()
        val engine =
            SyncEngine(
                provider = shrinkProvider,
                db = db,
                syncRoot = syncRoot,
                reporter = reporter,
                cacheRoot = TestScratch.directory("ud-guard-cache"),
                cacheKey = "guard-test",
            )
        return engine to shrinkProvider
    }

    private suspend fun seedHundredThenShrinkToSeventeen(
        engine: SyncEngine,
        remote: RemoteShrinkGuardTest.ShrinkFakeProvider,
    ) {
        repeat(100) { remote.putRemote("/f$it.txt", "v$it") }
        assertTrue(engine.enumerateRemoteIntoState(reset = false).complete)
        for (i in 17 until 100) remote.removeRemote("/f$i.txt")
        db.setSyncState("delta_cursor", "")
    }

    @Test
    fun the_remote_shrink_guard_throws_its_typed_outcome_with_no_flag_text() =
        runTest {
            val (engine, remote) = shrunkRemote(ProgressReporter.Silent)
            seedHundredThenShrinkToSeventeen(engine, remote)

            val ex = assertFailsWith<RemoteShrinkTrippedException> { engine.syncOnce(dryRun = false) }

            assertEquals(RemoteShrinkTripped(observedAlive = 17, baseline = 100, minPercent = 50), ex.trip)
            assertNoFlagText(ex.message)
            assertTrue("looks partial" in ex.message!!, ex.message)
            assertEquals(100, db.getEntryCount(), "an aborted pass reaps no row")
        }

    @Test
    fun a_remote_shrink_in_a_dry_run_is_reported_typed_not_as_a_warning_string() =
        runTest {
            val trips = Trips()
            val (seeder, remote) = shrunkRemote(ProgressReporter.Silent)
            seedHundredThenShrinkToSeventeen(seeder, remote)
            val snapshot = StateDatabase.snapshotOf(dbPath)
            try {
                SyncEngine(
                    provider = remote,
                    db = snapshot,
                    syncRoot = syncRoot,
                    reporter = trips,
                    cacheRoot = TestScratch.directory("ud-guard-cache-dry"),
                    cacheKey = "guard-test",
                ).syncOnce(dryRun = true)
            } finally {
                snapshot.close()
            }

            assertEquals(listOf(RemoteShrinkTripped(17, 100, 50)), trips.shrink)
            assertTrue(trips.warnings.none { "looks partial" in it }, trips.warnings.toString())
        }

    // --- empty-sync_root guard -------------------------------------------------------------------------------------

    private fun twelveTrackedNoneOnDisk() = seed((0 until 12).map { "/tracked-$it.txt" })

    @Test
    fun the_empty_sync_root_guard_throws_its_typed_outcome_with_no_flag_text() =
        runTest {
            twelveTrackedNoneOnDisk()

            val ex = assertFailsWith<EmptySyncRootTrippedException> { engine().syncOnce() }

            assertEquals(EmptySyncRootTripped(syncRoot.toString(), hydrated = 12, total = 12), ex.trip)
            assertNoFlagText(ex.message)
            assertTrue("probably points at the wrong directory" in ex.message!!, ex.message)
        }

    @Test
    fun an_empty_sync_root_in_a_dry_run_is_reported_typed_not_as_a_warning_string() =
        runTest {
            twelveTrackedNoneOnDisk()
            val trips = Trips()
            val snapshot = StateDatabase.snapshotOf(dbPath)
            try {
                engine(reporter = trips, db = snapshot).syncOnce(dryRun = true)
            } finally {
                snapshot.close()
            }

            assertEquals(listOf(EmptySyncRootTripped(syncRoot.toString(), 12, 12)), trips.emptyRoot)
            assertTrue(trips.warnings.none { "is empty, but state DB" in it }, trips.warnings.toString())
        }

    @Test
    fun the_stable_ipc_tokens_are_pinned() {
        assertEquals("remote_shrink_tripped", RemoteShrinkTripped.TOKEN)
        assertEquals("empty_sync_root_tripped", EmptySyncRootTripped.TOKEN)
    }
}
