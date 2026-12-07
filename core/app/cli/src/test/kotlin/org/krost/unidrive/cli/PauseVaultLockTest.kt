package org.krost.unidrive.cli

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.hydration.HydrationEvent
import org.krost.unidrive.hydration.PauseGate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1331: the vault lock and the pause reasons follow the quota hold's rules
 * (unidrive-daemon-design.md section 4.7, "The vault lock"). `daemon.resume` is refused while locked, `vault.lock`
 * keeps a person's or a timed pause and its timer and still stops sync, and `vault.unlock` ends only a
 * `vault_locked` pause. On a fake clock and scheduler, so nothing sleeps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PauseVaultLockTest {
    private val base = 1_700_000_000_000L

    private inner class Fixture(
        testScope: TestScope,
    ) {
        private val scheduler = testScope
        val now: Long get() = base + scheduler.currentTime
        val gate = PauseGate(clockMs = { now })
        val events = mutableListOf<HydrationEvent>()
        val handler = PauseRpcHandler(gate, testScope.backgroundScope) { events += it }

        fun pause(
            reason: String = "user",
            until: Long? = null,
            auto: Boolean = false,
        ): String {
            val untilMember = if (until == null) "" else ",\"until_ms\":$until"
            return handler.pause("""{"verb":"daemon.pause","reason":"$reason","auto":$auto$untilMember}""")
        }

        val locked get() = PauseGate.State(PauseRpcHandler.VAULT_LOCKED_REASON, base, true)
    }

    private val refused = """{"ok":false,"error":"vault_locked"}"""

    @Test
    fun `resume while the vault is locked is refused and changes nothing`() = runTest {
        with(Fixture(this)) {
            handler.pauseForVaultLock()
            events.clear()

            assertEquals(refused, handler.resume())
            assertEquals(locked, gate.current)
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun `a person's pause survives lock and unlock`() = runTest {
        with(Fixture(this)) {
            pause()
            val person = gate.current
            events.clear()

            handler.pauseForVaultLock()
            assertEquals(person, gate.current, "the lock keeps the person's pause")
            assertEquals(refused, handler.resume(), "the person's resume is refused while locked")
            assertEquals(person, gate.current)

            assertFalse(handler.resumeForVaultUnlock(), "the unlock ends no pause it did not begin")
            assertEquals(person, gate.current)
            assertTrue(events.isEmpty())

            assertEquals("""{"ok":true}""", handler.resume())
            assertNull(gate.current)
        }
    }

    @Test
    fun `a timed pause still expires on time after lock and unlock`() = runTest {
        with(Fixture(this)) {
            val until = now + 3_600_000
            pause(until = until)
            events.clear()

            handler.pauseForVaultLock()
            advanceTimeBy(1_000_000)
            runCurrent()
            assertFalse(handler.resumeForVaultUnlock())
            assertEquals(PauseGate.State("user", base, false, until), gate.current)

            advanceTimeBy(3_600_000 - 1_000_000 - 1)
            runCurrent()
            assertTrue(gate.isPaused, "one millisecond early")
            advanceTimeBy(1)
            runCurrent()
            assertNull(gate.current)
            assertEquals(listOf<HydrationEvent>(HydrationEvent.Resumed(HydrationEvent.Resumed.TIMEOUT)), events)
        }
    }

    @Test
    fun `unlock resumes a plain lock`() = runTest {
        with(Fixture(this)) {
            handler.pauseForVaultLock()
            assertEquals(locked, gate.current)
            assertEquals(listOf<HydrationEvent>(HydrationEvent.Paused(PauseRpcHandler.VAULT_LOCKED_REASON, base, true)), events)
            events.clear()

            assertTrue(handler.resumeForVaultUnlock())
            assertNull(gate.current)
            assertEquals(listOf<HydrationEvent>(HydrationEvent.Resumed()), events)
        }
    }

    @Test
    fun `a timed pause that runs out while locked hands over to the lock, not to running`() = runTest {
        with(Fixture(this)) {
            val until = now + 1_000
            pause(until = until)
            handler.pauseForVaultLock()
            events.clear()

            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(locked, gate.current, "sync stays stopped by the lock")
            assertEquals(listOf<HydrationEvent>(HydrationEvent.Paused(PauseRpcHandler.VAULT_LOCKED_REASON, base, true)), events)
            events.clear()

            assertTrue(handler.resumeForVaultUnlock())
            assertNull(gate.current)
            assertEquals(listOf<HydrationEvent>(HydrationEvent.Resumed()), events)
        }
    }

    @Test
    fun `a refused resume while locked keeps the timer`() = runTest {
        with(Fixture(this)) {
            val until = now + 1_000
            pause(until = until)
            handler.pauseForVaultLock()
            assertEquals(refused, handler.resume())
            assertFalse(handler.resumeForVaultUnlock())

            advanceTimeBy(1_000)
            runCurrent()
            assertNull(gate.current, "the timer the refused resume left in place ends the pause")
        }
    }

    @Test
    fun `the lock replaces a client's untimed automatic pause`() = runTest {
        with(Fixture(this)) {
            pause(reason = "metered", auto = true)
            events.clear()

            handler.pauseForVaultLock()
            assertEquals(locked, gate.current)
            assertEquals(listOf<HydrationEvent>(HydrationEvent.Paused(PauseRpcHandler.VAULT_LOCKED_REASON, base, true)), events)
        }
    }

    @Test
    fun `unlock does not lift a pause taken over the lock`() = runTest {
        with(Fixture(this)) {
            handler.pauseForVaultLock()
            pause(reason = "metered", auto = true)
            events.clear()

            assertFalse(handler.resumeForVaultUnlock())
            assertEquals(PauseGate.State("metered", base, true), gate.current)
            assertTrue(events.isEmpty())
        }
    }

    // ── the quota hold (#1073) under the lock ───────────────────────────────────────────────────────

    @Test
    fun `lock over the quota hold takes the lock and the quota release cannot end it`() = runTest {
        with(Fixture(this)) {
            assertTrue(handler.pauseForQuota())
            handler.pauseForVaultLock()
            assertEquals(locked, gate.current)
            events.clear()

            assertFalse(handler.resumeForQuotaRelease())
            assertEquals(locked, gate.current)
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun `the quota hold keeps a person's pause under the lock and unlock leaves it`() = runTest {
        with(Fixture(this)) {
            pause()
            val person = gate.current
            handler.pauseForVaultLock()
            events.clear()

            assertFalse(handler.pauseForQuota())
            assertEquals(person, gate.current)
            assertFalse(handler.resumeForVaultUnlock())
            assertEquals(person, gate.current)
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun `the quota hold does not take a timed automatic pause the lock stands behind`() = runTest {
        with(Fixture(this)) {
            pause(reason = "metered", auto = true, until = now + 1_000)
            handler.pauseForVaultLock()
            events.clear()

            assertFalse(handler.pauseForQuota(), "the lock stands; the hold would end with a release while locked")
            assertEquals(PauseGate.State("metered", base, true, base + 1_000), gate.current)
            assertFalse(handler.resumeForQuotaRelease())

            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(locked, gate.current)
        }
    }
}
