package org.krost.unidrive.cli

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * archive#891: the daemon's health line fires exactly once per interval on the serve scope's virtual time, logs
 * nothing at start, and stops with the scope; the rendered line carries the daemon's numbers in key=value
 * form, grep-able by scripts/dev/log-watch.sh.
 */
class HealthLineTest {
    @Test
    fun `one health line per interval and none after shutdown`() =
        runTest {
            val lines = mutableListOf<String>()
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 1_000,
                    scope = backgroundScope,
                    enumeration = { "running" to 5 },
                    uploadQueueDepth = { 2 },
                    logLine = { lines += it },
                ).start()
            assertEquals(0, lines.size, "nothing is logged at start")
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(1, lines.size, "one line per interval")
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(2, lines.size, "one line per interval")
            job.cancelAndJoin()
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, lines.size, "nothing after shutdown")
        }

    @Test
    fun `the line carries the heap, gc, threads, enumeration and upload queue in key=value form`() =
        runTest {
            val scope = kotlinx.coroutines.CoroutineScope(Job())
            val rendered = DaemonHealthLine(intervalMs = 60_000, scope = scope).render()
        for (key in listOf("heap_used_mib=", "heap_committed_mib=", "heap_max_mib=", "gc_count=", "gc_time_ms=", "threads=")) {
            assertTrue(key in rendered, "the JVM fields are always present: $rendered")
        }
        assertTrue("enumeration=" !in rendered && "items=" !in rendered && "upload_queue=" !in rendered, "absent suppliers leave their fields out: $rendered")

        val full =
            DaemonHealthLine(
                intervalMs = 60_000,
                scope = scope,
                enumeration = { "running" to 141_000 },
                uploadQueueDepth = { 3 },
            ).render()
        assertTrue(" enumeration=running" in full && " items=141000" in full, full)
        assertTrue(" upload_queue=3" in full, full)
        assertTrue(rendered.startsWith("health "), "the line is named and key=value: $rendered")
        }

    // gkrost/unidrive-cli#1213: while a transfer or an enumeration runs, the line comes every 10 s so heap,
    // GC and queue depth can be laid under a throughput curve. The enumeration's running state is one of the
    // two signals; a minute holds six lines instead of one.
    @Test
    fun `a health line comes every 10 s while an enumeration runs`() =
        runTest {
            val lines = mutableListOf<String>()
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    enumeration = { "running" to 5 },
                    logLine = { lines += it },
                ).start()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(6, lines.size, "six lines in one minute at the 10 s cadence: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213: the upload queue is the other signal — pending uploads hold the 10 s cadence.
    @Test
    fun `a health line comes every 10 s while the upload queue holds work`() =
        runTest {
            val lines = mutableListOf<String>()
            var depth: Int? = 2
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    uploadQueueDepth = { depth },
                    logLine = { lines += it },
                ).start()
            advanceTimeBy(30_000)
            runCurrent()
            assertEquals(3, lines.size, "three lines in half a minute at the 10 s cadence: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213: with nothing running, the line keeps the minutes cadence.
    @Test
    fun `the health line falls back to the minute cadence when nothing runs`() =
        runTest {
            val lines = mutableListOf<String>()
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    enumeration = { "idle" to null },
                    uploadQueueDepth = { 0 },
                    logLine = { lines += it },
                ).start()
            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(2, lines.size, "two lines in two minutes at the minute cadence: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213: a failed enumeration is not a running one — the minutes cadence holds.
    @Test
    fun `a failed enumeration does not hold the 10 s cadence`() =
        runTest {
            val lines = mutableListOf<String>()
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    enumeration = { "failed" to 7 },
                    logLine = { lines += it },
                ).start()
            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(2, lines.size, "the failure does not keep the active cadence: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213: an upload queue nobody has read yet is unknown, not work in flight — the
    // minutes cadence holds (a front-end must not read an unknown as "nothing pending", but neither as busy).
    @Test
    fun `an upload queue depth nobody has read does not hold the 10 s cadence`() =
        runTest {
            val lines = mutableListOf<String>()
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    uploadQueueDepth = { null },
                    logLine = { lines += it },
                ).start()
            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(2, lines.size, "the unknown depth does not keep the active cadence: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213: the cadence is decided when the wait starts, so a queue that drains while a
    // line is already scheduled still gets that line at the active cadence — and the NEXT wait is a full
    // minute, no half-interval line right after the last byte.
    @Test
    fun `after the queue drains the next line waits the full minute cadence`() =
        runTest {
            val lines = mutableListOf<String>()
            var depth: Int? = 3
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    uploadQueueDepth = { depth },
                    logLine = { lines += it },
                ).start()
            runCurrent() // the first wait is committed at the active cadence while the queue holds work
            depth = 0 // the queue drains while that wait is running
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(1, lines.size, "the line the drain cannot unschedule still comes at the active cadence")
            advanceTimeBy(59_000)
            runCurrent()
            assertEquals(1, lines.size, "no line before the full minute has passed: $lines")
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(2, lines.size, "the second line comes a full minute after the first")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213: the fill direction of the same decision rule — a transfer that starts mid-wait
    // does not cut the running minute wait short; the line comes at the full interval and the NEXT wait is
    // the 10 s active cadence.
    @Test
    fun `a queue that fills mid wait is not interrupted and the next wait holds the 10 s cadence`() =
        runTest {
            val lines = mutableListOf<String>()
            var depth: Int? = 0
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    uploadQueueDepth = { depth },
                    logLine = { lines += it },
                ).start()
            runCurrent() // the first wait is committed at the minute cadence: the queue is empty
            depth = 3 // uploads start while the minute wait is running
            advanceTimeBy(59_000)
            runCurrent()
            assertEquals(0, lines.size, "the running minute wait is not interrupted by the fill")
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(1, lines.size, "the line comes at the full interval even though the queue filled: $lines")
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, lines.size, "the next wait is the 10 s active cadence: $lines")
            job.cancelAndJoin()
        }
}
