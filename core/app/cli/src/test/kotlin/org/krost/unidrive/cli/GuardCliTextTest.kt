package org.krost.unidrive.cli

import org.krost.unidrive.engine.RemoteShrinkTripped
import org.krost.unidrive.engine.RemoteShrinkTrippedException
import org.krost.unidrive.sync.EmptySyncRootTripped
import org.krost.unidrive.sync.EmptySyncRootTrippedException
import org.krost.unidrive.sync.ProgressReporter
import org.krost.unidrive.sync.ScopeGuardTripped
import org.krost.unidrive.sync.ScopeGuardTrippedException
import org.krost.unidrive.sync.SyncRootChangedTripped
import org.krost.unidrive.sync.SyncRootChangedTrippedException
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#267: the CLI maps the remote-shrink and empty-sync_root outcomes to the text, the exit code and the
 * flag hints it always printed. The expected strings are literals on purpose: rebuilt from [GuardCliText], a change to the
 * wording would pass unnoticed.
 */
class GuardCliTextTest {
    private val shrink = RemoteShrinkTripped(observedAlive = 17, baseline = 5917, minPercent = 50)
    private val emptyRoot = EmptySyncRootTripped("/home/alice/InternxtTest", hydrated = 149, total = 205)

    private val shrinkText =
        "Remote enumeration looks partial: a full scan observed only 17 live remote item(s) vs 5917 previously-tracked " +
            "(< 50%). Refusing to reconcile to avoid spurious mass uploads/deletes from an incomplete listing. " +
            "Do NOT use --force-delete (it would apply the bad plan). Re-run when the connection is " +
            "healthy; if you really removed most remote files, rebuild with --reset."
    private val emptyRootText =
        "Local sync_root '/home/alice/InternxtTest' is empty, but state DB knows " +
            "149 previously-hydrated entries (of 205 total). sync_root probably points " +
            "at the wrong directory. To rehydrate from cloud, re-run with --download-only. " +
            "To proceed with a bidirectional sync after an intentional local wipe, " +
            "re-run with --force-delete."

    @Test
    fun a_tripped_guard_aborts_with_the_same_sync_error_line_and_exit_code() {
        val shrinkFailure = RemoteShrinkTrippedException(shrink)
        val emptyFailure = EmptySyncRootTrippedException(emptyRoot)

        assertEquals("Sync error: $shrinkText", SyncCommand.renderSyncFailure(shrinkFailure))
        assertEquals("Sync error: $emptyRootText", SyncCommand.renderSyncFailure(emptyFailure))
        // Operator-facing as before: no class name, no stack trace under -v; the run fails with exit 1.
        assertTrue(SyncCommand.isOperatorFacing(shrinkFailure))
        assertTrue(SyncCommand.isOperatorFacing(emptyFailure))
        assertEquals(1, SyncCommand.exitCodeFor(shrinkFailure, 0))
        assertEquals(1, SyncCommand.exitCodeFor(emptyFailure, 0))
    }

    @Test
    fun watch_boot_failure_keeps_guard_recovery_hint() {
        assertEquals("Boot sync failed: $shrinkText", GuardCliText.watchBootFailureLine(RemoteShrinkTrippedException(shrink)))
        assertEquals("Boot sync failed: $emptyRootText", GuardCliText.watchBootFailureLine(EmptySyncRootTrippedException(emptyRoot)))
        assertEquals("Boot sync failed: boom", GuardCliText.watchBootFailureLine(RuntimeException("boom")))
    }

    @Test
    fun watch_cycle_failure_keeps_guard_recovery_hint() {
        assertEquals(
            "Sync cycle failed (attempt 2), retrying in 30s: $shrinkText",
            GuardCliText.watchCycleFailureLine(2, 30_000, RemoteShrinkTrippedException(shrink)),
        )
        assertEquals(
            "Sync cycle failed (attempt 1), retrying in 5s: $emptyRootText",
            GuardCliText.watchCycleFailureLine(1, 5_000, EmptySyncRootTrippedException(emptyRoot)),
        )
        assertEquals(
            "Sync cycle failed (attempt 3), retrying in 60s: boom",
            GuardCliText.watchCycleFailureLine(3, 60_000, RuntimeException("boom")),
        )
    }

    @Test
    fun a_dry_run_trip_prints_the_same_warn_line() {
        val originalErr = System.err
        val err = ByteArrayOutputStream()
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        try {
            CliProgressReporter().onSafeguard(shrink)
            CliProgressReporter().onSafeguard(emptyRoot)
        } finally {
            System.setErr(originalErr)
        }
        val nl = System.lineSeparator()
        assertEquals("  WARN: $shrinkText$nl  WARN: $emptyRootText$nl", err.toString(Charsets.UTF_8))
    }

    @Test
    fun the_sync_reporter_hands_both_guards_on_typed_to_every_delegate() {
        // The interface default would turn them into onWarning here, and the IPC reporter would lose its token.
        val seen = mutableListOf<String>()
        val recorder =
            object : ProgressReporter by ProgressReporter.Silent {
                override fun onWarning(message: String) {
                    seen += "warning"
                }

                override fun onSafeguard(trip: RemoteShrinkTripped) {
                    seen += "shrink ${trip.observedAlive}/${trip.baseline}"
                }

                override fun onSafeguard(trip: EmptySyncRootTripped) {
                    seen += "empty ${trip.hydrated}/${trip.total}"
                }
            }
        val composite = CompositeReporter(listOf(recorder, recorder))
        composite.onSafeguard(shrink)
        composite.onSafeguard(emptyRoot)
        assertEquals(listOf("shrink 17/5917", "shrink 17/5917", "empty 149/205", "empty 149/205"), seen)
    }

    private val rootChanged = SyncRootChangedTripped("/home/u/Old", "/home/u/OneDrive")
    private val scope = ScopeGuardTripped(listOf("/Documents", "/Photos"))

    // The strings below are the engine's exception messages as they were before the guards were typed (git show 0bbd3856).
    private val rootChangedText =
        "sync_root changed from '/home/u/Old' to '/home/u/OneDrive'. " +
            "The state DB still indexes the old tree and would produce " +
            "spurious del-remote actions. Run with --reset to wipe state " +
            "and re-sync from scratch, or revert sync_root in config.toml."
    private val scopeText =
        "UD-256: this profile has been used with scoped operations " +
            "(--sync-path) in the past. Persisted effective_scope: '/Documents', '/Photos'. " +
            "Running un-scoped bidirectional reconciliation would treat " +
            "every cloud path outside the persisted scope as a deletion " +
            "candidate. Either: (a) pass --sync-path <one of the above> " +
            "to operate within the existing scope, or (b) pass --full-tree " +
            "to clear the persisted scope and re-enable whole-cloud " +
            "reconciliation (DANGER — this is the path that produced the " +
            "2026-05-16 405-folder-delete incident; only use when the " +
            "local sync_root is known to mirror the entire cloud)."

    @Test
    fun the_root_and_scope_aborts_print_the_text_the_engine_threw_before_they_were_typed() {
        val rootFailure = SyncRootChangedTrippedException(rootChanged)
        val scopeFailure = ScopeGuardTrippedException(scope)

        assertEquals("Sync error: $rootChangedText", SyncCommand.renderSyncFailure(rootFailure))
        assertEquals("Sync error: $scopeText", SyncCommand.renderSyncFailure(scopeFailure))
        assertTrue(SyncCommand.isOperatorFacing(rootFailure))
        assertTrue(SyncCommand.isOperatorFacing(scopeFailure))
        assertEquals(1, SyncCommand.exitCodeFor(rootFailure, 0))
        assertEquals(1, SyncCommand.exitCodeFor(scopeFailure, 0))
        assertEquals("Boot sync failed: $rootChangedText", GuardCliText.watchBootFailureLine(rootFailure))
        assertEquals("Boot sync failed: $scopeText", GuardCliText.watchBootFailureLine(scopeFailure))
    }

    @Test
    fun a_dry_run_scope_trip_prints_the_same_warn_line_and_the_root_trip_prints_none() {
        val originalErr = System.err
        val err = ByteArrayOutputStream()
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        try {
            CliProgressReporter().onSafeguard(rootChanged)
            CliProgressReporter().onSafeguard(scope)
        } finally {
            System.setErr(originalErr)
        }
        assertEquals("  WARN: $scopeText${System.lineSeparator()}", err.toString(Charsets.UTF_8))
    }

    @Test
    fun the_sync_reporter_hands_the_root_and_scope_guards_on_typed_to_every_delegate() {
        val seen = mutableListOf<String>()
        val recorder =
            object : ProgressReporter by ProgressReporter.Silent {
                override fun onWarning(message: String) {
                    seen += "warning"
                }

                override fun onSafeguard(trip: SyncRootChangedTripped) {
                    seen += "root ${trip.storedRoot}"
                }

                override fun onSafeguard(trip: ScopeGuardTripped) {
                    seen += "scope ${trip.persistedScope}"
                }
            }
        val composite = CompositeReporter(listOf(recorder, recorder))
        composite.onSafeguard(rootChanged)
        composite.onSafeguard(scope)
        assertEquals(
            listOf("root /home/u/Old", "root /home/u/Old", "scope [/Documents, /Photos]", "scope [/Documents, /Photos]"),
            seen,
        )
    }
}
