package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#267: the sync_root-changed and the scope-persistence guards reach the caller as typed outcomes, the
 * engine's text names no CLI flag, and the reporter is handed the trip with its fields. If these are loosened, the engine
 * is back to carrying `--reset`, `--sync-path` and `--full-tree` in its exceptions.
 */
class RootScopeGuardTrippedTest : DeleteSafeguardFixture() {
    private class Trips : ProgressReporter by ProgressReporter.Silent {
        val rootChanged = mutableListOf<SyncRootChangedTripped>()
        val scope = mutableListOf<ScopeGuardTripped>()
        val warnings = mutableListOf<String>()

        override fun onWarning(message: String) {
            warnings += message
        }

        override fun onSafeguard(trip: SyncRootChangedTripped) {
            rootChanged += trip
        }

        override fun onSafeguard(trip: ScopeGuardTripped) {
            scope += trip
        }
    }

    private fun assertNoFlagText(message: String?) {
        assertNotNull(message)
        for (flag in listOf("--reset", "--sync-path", "--full-tree", "--")) {
            assertFalse(flag in message, "the engine's text must not name $flag: $message")
        }
    }

    private fun scopedProfile() = db.setSyncState("effective_scope", "/Documents\t/Photos")

    // --- sync_root-changed guard -----------------------------------------------------------------------------------

    @Test
    fun the_sync_root_changed_guard_aborts_with_its_typed_outcome_and_no_flag_text() =
        runTest {
            db.setSyncState("sync_root", "/old/root")

            val ex = assertFailsWith<SyncRootChangedTrippedException> { engine().syncOnce() }

            assertIs<IllegalStateException>(ex)
            val current = syncRoot.toAbsolutePath().normalize().toString()
            assertEquals(SyncRootChangedTripped("/old/root", current), ex.trip)
            assertNoFlagText(ex.message)
            assertTrue("sync_root changed from '/old/root' to '$current'" in ex.message!!, ex.message)
        }

    @Test
    fun the_sync_root_changed_trip_reaches_the_reporter_with_its_fields_before_the_abort() =
        runTest {
            db.setSyncState("sync_root", "/old/root")
            val trips = Trips()

            val snapshot = StateDatabase.snapshotOf(dbPath)
            try {
                assertFailsWith<SyncRootChangedTrippedException> { engine(reporter = trips, db = snapshot).syncOnce(dryRun = true) }
            } finally {
                snapshot.close()
            }

            val current = syncRoot.toAbsolutePath().normalize().toString()
            assertEquals(listOf(SyncRootChangedTripped("/old/root", current)), trips.rootChanged)
            assertTrue(trips.warnings.none { "sync_root changed" in it }, trips.warnings.toString())
        }

    // --- scope-persistence guard -----------------------------------------------------------------------------------

    @Test
    fun the_scope_guard_aborts_a_real_run_with_its_typed_outcome_and_no_flag_text() =
        runTest {
            scopedProfile()

            val ex = assertFailsWith<ScopeGuardTrippedException> { engine().syncOnce() }

            assertIs<IllegalStateException>(ex)
            assertEquals(ScopeGuardTripped(listOf("/Documents", "/Photos")), ex.trip)
            assertNoFlagText(ex.message)
            assertTrue("'/Documents', '/Photos'" in ex.message!!, ex.message)
        }

    @Test
    fun the_scope_guard_in_a_dry_run_is_reported_typed_not_as_a_warning_string() =
        runTest {
            scopedProfile()
            val trips = Trips()
            val snapshot = StateDatabase.snapshotOf(dbPath)
            try {
                engine(reporter = trips, db = snapshot).syncOnce(dryRun = true)
            } finally {
                snapshot.close()
            }

            assertEquals(listOf(ScopeGuardTripped(listOf("/Documents", "/Photos"))), trips.scope)
            assertTrue(trips.warnings.none { "scoped operations" in it }, trips.warnings.toString())
        }

    @Test
    fun the_stable_ipc_tokens_are_pinned() {
        assertEquals("sync_root_changed_tripped", SyncRootChangedTripped.TOKEN)
        assertEquals("scope_guard_tripped", ScopeGuardTripped.TOKEN)
    }
}
