package org.krost.unidrive.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.sync.EnumerateResult
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * gkrost/unidrive-cli#1082: while the provider's push channel is up its hints replace the 60 s poll. The poll stretches to a
 * safety interval and comes back to 60 s the moment the channel drops. Virtual time throughout.
 */
class EnumeratePollerPushTest {
    private val intervalMs = 60_000L
    private val safetyMs = 600_000L

    private fun pollTest(body: suspend TestScope.(CoroutineScope) -> Unit) =
        runTest {
            val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
            try {
                body(scope)
            } finally {
                scope.cancel()
            }
        }

    private fun poller(
        engine: RecordingEngine,
        scope: CoroutineScope,
        pushHealthy: () -> Boolean,
    ) = EnumeratePoller(
        handler = EnumerateRpcHandler(engine, scope, emit = {}),
        intervalMs = intervalMs,
        scope = scope,
        jitter = { it },
        pushHealthy = pushHealthy,
        pushSafetyIntervalMs = safetyMs,
    )

    private suspend fun TestScope.step(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `the poll pauses while push is up and a safety poll still runs`() =
        pollTest { scope ->
            val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
            poller(engine, scope) { true }.start()
            step(1)
            assertEquals(1, engine.enumerateCount.get(), "the catch-up poll at start")

            step(safetyMs - 60_000L)
            assertEquals(1, engine.enumerateCount.get(), "no poll for 9 minutes while push is up")

            step(60_000L + 1)
            assertEquals(2, engine.enumerateCount.get(), "the safety poll runs after ${safetyMs}ms")
        }

    @Test
    fun `the poll resumes when push drops`() =
        pollTest { scope ->
            var up = true
            val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
            poller(engine, scope) { up }.start()
            step(1)
            step(150_000L)
            assertEquals(1, engine.enumerateCount.get(), "push is up: no poll yet")

            up = false
            step(intervalMs + 1)
            assertEquals(2, engine.enumerateCount.get(), "push dropped: a poll within one interval")

            step(intervalMs + 1)
            assertEquals(3, engine.enumerateCount.get(), "and the 60 s cadence is back")
        }

    @Test
    fun `the poll keeps its interval while push is down`() =
        pollTest { scope ->
            val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
            poller(engine, scope) { false }.start()
            step(1)
            step(intervalMs)
            step(intervalMs)

            assertEquals(3, engine.enumerateCount.get())
        }

    @Test
    fun `a push that came up during a pass does not stretch the next sleep`() =
        pollTest { scope ->
            val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
            var calls = 0
            // down when the first pass starts, up when it ends: its answer may predate a change the channel missed
            poller(engine, scope) { calls++ > 0 }.start()
            step(1)
            assertEquals(1, engine.enumerateCount.get())

            step(intervalMs + 1)
            assertEquals(2, engine.enumerateCount.get(), "the next poll is one plain interval later")
        }

    @Test
    fun `a hint during a stretched sleep still runs the poll after the quiet window`() =
        pollTest { scope ->
            val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
            val poller = poller(engine, scope) { true }
            poller.start()
            step(1)

            step(200_000L)
            poller.wake()
            step(EnumeratePoller.DEFAULT_HINT_QUIET_MS + 1)

            assertEquals(2, engine.enumerateCount.get())
        }

    @Test
    fun `a failed poll backs off as before while push is up`() =
        pollTest { scope ->
            val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = false, error = "boom"))
            poller(engine, scope) { true }.start()
            step(1)
            assertEquals(1, engine.enumerateCount.get())

            step(240_000L + 1) // one back-off step (x4), not the safety interval
            assertEquals(2, engine.enumerateCount.get())
        }
}
