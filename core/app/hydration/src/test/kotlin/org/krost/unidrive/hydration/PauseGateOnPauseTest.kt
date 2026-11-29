package org.krost.unidrive.hydration

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

/** gkrost/unidrive-cli#1083: the push channel follows the pause through these two listeners. */
class PauseGateOnPauseTest {
    @Test
    fun `a pause listener runs when a running gate is paused and not when a pause is updated`() {
        val gate = PauseGate()
        val calls = AtomicInteger()
        gate.onPause { calls.incrementAndGet() }

        gate.pause("user", auto = false)
        gate.pause("quota", auto = true)

        assertEquals(1, calls.get())
    }

    @Test
    fun `a pause listener runs again for the next pause after a resume`() {
        val gate = PauseGate()
        val calls = AtomicInteger()
        gate.onPause { calls.incrementAndGet() }

        gate.pause("user", auto = false)
        gate.resume()
        gate.pause("user", auto = false)

        assertEquals(2, calls.get())
    }
}
