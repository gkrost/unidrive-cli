package org.krost.unidrive.sync

import org.krost.unidrive.testing.TestScratch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1333: [IpcProgressReporter] hands its new state to the server together with its line, as one step under
 * the lock a `sync.subscribe` takes its start and its dump's state under. A subscribe can then see the state and the line
 * both before or both after it. Were the state set apart from the line, a subscribe landing between the two would show the
 * new state in its dump and get the line live as well, or, the other way round, miss both.
 *
 * Holding that lock stands in for the subscribe: while the reporter's thread waits for it, the state a dump would show must
 * still be the old one. Each reporter call that changes the state is checked, since each could be split on its own. The state
 * the step reads is taken under the lock too: a state that moves while a reporter waits for the lock is not built over.
 *
 * If this test is deleted or loosened, a reporter that sets its state apart from its line, or reads it before the lock, passes unseen.
 */
class IpcProgressReporterStateStepTest {
    private fun awaitBlocked(t: Thread) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (t.state != Thread.State.BLOCKED && t.isAlive && System.nanoTime() < deadline) Thread.onSpinWait()
        assertEquals(Thread.State.BLOCKED, t.state, "the reporter waits for the stream's lock")
    }

    @Test
    fun a_reporter_state_change_and_its_line_are_one_step_for_a_subscriber() {
        val server = IpcServer(TestScratch.directory("ipc-state-step").resolve("s.sock"))
        val reporter = IpcProgressReporter(server, "p")
        val calls: List<Pair<String, () -> Unit>> =
            listOf(
                "sync_started" to { reporter.emitSyncStarted() },
                "scan_progress" to { reporter.onScanProgress("remote", 7) },
                "reconcile_progress" to { reporter.onReconcileProgress(3, 9) },
                "action_count" to { reporter.onActionCount(5, 5, null) },
                "action_progress" to { reporter.onActionProgress(1, 5, "download", "/a") },
                "sync_complete" to { reporter.onSyncComplete(1, 0, 0, 10, emptyMap(), 0) },
            )
        for ((name, call) in calls) {
            val before = server.syncState
            val reporterThread =
                server.underSyncStreamLockForTest {
                    val t = thread(name = "reporter-$name") { call() }
                    awaitBlocked(t)
                    assertEquals(before, server.syncState, "$name: the state changed before its line had its place on the stream")
                    t
                }
            reporterThread.join(10_000)
            assertTrue(!reporterThread.isAlive, "$name: the reporter finished")
            assertNotEquals(before, server.syncState, "$name: the state changed with its line")
        }
        server.close()
    }

    @Test
    fun a_reporter_step_reads_the_state_it_changes_under_the_lock() {
        val server = IpcServer(TestScratch.directory("ipc-state-step").resolve("step-read.sock"))
        val reporter = IpcProgressReporter(server, "p")
        val reporterThread =
            server.underSyncStreamLockForTest {
                server.setStateForTest(IpcServer.SyncState(profile = "p", actionTotal = 1))
                val t =
                    thread(name = "reporter-step-read") {
                        reporter.onScanProgress("remote", 7)
                    }
                awaitBlocked(t)
                // The state moves while the reporter waits for the lock: a step that read before the lock would build its
                // scan on the value from before it and lose this one.
                server.setStateForTest(IpcServer.SyncState(profile = "p", actionTotal = 9))
                t
            }
        reporterThread.join(10_000)
        assertTrue(!reporterThread.isAlive, "the reporter finished")
        assertEquals(
            IpcServer.SyncState(profile = "p", phase = "remote", scanCount = 7, actionTotal = 9),
            server.syncState,
            "the step read the state under the lock, so the change made while it waited is not lost",
        )
        server.close()
    }
}
