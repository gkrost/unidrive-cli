package org.krost.unidrive.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** #1455 item 2: one INFO line per shutdown phase with its duration; fake clock, no real time. */
class ShutdownPhasesTest {
    private val lines = mutableListOf<String>()
    private var nanos = 0L
    private val phases = ShutdownPhases({ lines += it }, { nanos })

    private fun advanceMs(ms: Long) {
        nanos += ms * 1_000_000L
    }

    @Test
    fun `phase lines are emitted in the order the phases ran, each with its own duration`() {
        phases.phase("server-close") { advanceMs(5) }
        phases.phase("upload-drain") { advanceMs(12_000) }
        phases.phase("database-close") { advanceMs(0) }
        assertEquals(
            listOf(
                "daemon: shutdown phase 'server-close' done in 5 ms",
                "daemon: shutdown phase 'upload-drain' done in 12000 ms",
                "daemon: shutdown phase 'database-close' done in 0 ms",
            ),
            lines,
        )
    }

    @Test
    fun `a phase that throws still logs its line with the duration and rethrows`() {
        val e = assertFailsWith<IllegalStateException> {
            phases.phase("provider-close") {
                advanceMs(7)
                error("boom")
            }
        }
        assertEquals("boom", e.message)
        assertEquals(listOf("daemon: shutdown phase 'provider-close' failed: IllegalStateException in 7 ms"), lines)
    }

    @Test
    fun `a failed phase does not hide the lines of the phases before and after it`() {
        phases.phase("a") { advanceMs(1) }
        runCatching { phases.phase("b") { advanceMs(2); error("x") } }
        phases.phase("c") { advanceMs(3) }
        assertEquals(
            listOf(
                "daemon: shutdown phase 'a' done in 1 ms",
                "daemon: shutdown phase 'b' failed: IllegalStateException in 2 ms",
                "daemon: shutdown phase 'c' done in 3 ms",
            ),
            lines,
        )
    }

    @Test
    fun `a phase returns its block's value`() {
        assertEquals(42, phases.phase("x") { 42 })
    }

    @Test
    fun `a swallowed failure is logged as failed and the next phase still runs`() {
        var ran = false
        phases.quietly("database-close") { advanceMs(4); error("boom") }
        phases.quietly("lock-release") { ran = true }
        assertEquals(true, ran)
        assertEquals(
            listOf(
                "daemon: shutdown phase 'database-close' failed: IllegalStateException in 4 ms",
                "daemon: shutdown phase 'lock-release' done in 0 ms",
            ),
            lines,
        )
    }

    @Test
    fun `a swallowed failure hands its throwable to the debug sink`() {
        val seen = mutableListOf<Pair<String, Throwable>>()
        val p = ShutdownPhases({ lines += it }, { nanos }, { m, t -> seen += m to t })
        p.quietly("database-close") { error("busy") }
        assertEquals(1, seen.size)
        assertEquals("busy", seen[0].second.message)
        assertEquals(true, "database-close" in seen[0].first)
    }
}
