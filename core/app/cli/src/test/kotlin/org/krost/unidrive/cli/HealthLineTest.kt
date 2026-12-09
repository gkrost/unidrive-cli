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

    // gkrost/unidrive-cli#1213, review 6258046589: a fill mid-wait is discovered at the next wake of the short
    // grid, and from then on the work holds the 10 s cadence — the old rule (the idle wait runs its course,
    // the active cadence starts after the interval line) hid a whole transfer that started just after the
    // idle check, so the committed idle deadline now yields to the active one.
    @Test
    fun `a queue that fills mid wait is discovered at the next wake and holds the 10 s cadence`() =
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
            runCurrent() // the minute deadline is armed at the minute cadence: the queue is empty
            depth = 3 // uploads start while the minute deadline is running
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(0, lines.size, "the wake that discovers the fill only pulls the deadline, no line yet")
            advanceTimeBy(50_000)
            runCurrent()
            assertEquals(5, lines.size, "from the pulled active deadline a line every 10 s while the queue holds work: $lines")
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(6, lines.size, "the cadence holds while the work lasts: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213, review 6258046589: a transfer that starts inside a committed idle wait and
    // finishes before the minute is out must still be visible — at least one line while it runs. The old
    // wait-once cadence produced zero lines while busy: the 60 s sleep swallowed the whole transfer.
    @Test
    fun `a transfer that starts and ends inside one idle wait gets a line while it runs`() =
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
            runCurrent() // the minute deadline is armed with the queue empty
            advanceTimeBy(1_000)
            runCurrent()
            depth = 3 // a transfer starts one second into the idle wait
            advanceTimeBy(19_000)
            runCurrent()
            assertEquals(1, lines.size, "a line comes at the pulled active deadline while the transfer still runs: $lines")
            advanceTimeBy(6_000)
            runCurrent()
            depth = 0 // it finishes 26 s in, before the minute is out
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, lines.size, "the line the transfer armed still comes after the drain: $lines")
            advanceTimeBy(53_000)
            runCurrent()
            assertEquals(2, lines.size, "nothing further before the full minute has passed: $lines")
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(3, lines.size, "the next line waits a full minute after the last: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213: a transfer that spans several active intervals gets a line per active
    // interval while it runs, plus the one line its last active arm had already committed.
    @Test
    fun `a transfer spanning several active intervals gets a line per active interval`() =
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
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            depth = 3 // the transfer runs from 1 s to 45 s: four active intervals on the 10 s grid
            advanceTimeBy(19_000)
            runCurrent()
            assertEquals(1, lines.size, "the first active line at 20 s: $lines")
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(2, lines.size, "the second active line at 30 s: $lines")
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(3, lines.size, "the third active line at 40 s, all while the transfer runs: $lines")
            advanceTimeBy(5_000)
            runCurrent()
            depth = 0 // drained at 45 s
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(4, lines.size, "the line the last active arm committed still comes after the drain: $lines")
            advanceTimeBy(54_000)
            runCurrent()
            assertEquals(4, lines.size, "then the idle cadence: nothing before the full minute: $lines")
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(5, lines.size, "the next line a full minute after the last: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213: the cost of the wake grid — one sample of each supplier per 10 s wake,
    // plus the arm before the loop and the rendered line itself; both suppliers are sampled the same
    // number of times. Seven samples per supplier per steady-state minute while idle (six wakes, one
    // render), eight in the first (the arm); all in-process reads, no new state.db traffic while idle.
    @Test
    fun `the wake grid samples the suppliers once per wake plus the arm and the rendered line`() =
        runTest {
            var enumerationCalls = 0
            var depthCalls = 0
            val lines = mutableListOf<String>()
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    enumeration = { enumerationCalls++; "idle" to null },
                    uploadQueueDepth = { depthCalls++; 0 },
                    logLine = { lines += it },
                ).start()
            runCurrent() // the arm
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(1, lines.size, "one line in the idle minute")
            assertEquals(8, enumerationCalls, "the arm, six wakes, the rendered line")
            assertEquals(enumerationCalls, depthCalls, "both suppliers are sampled together, once per wake")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213, review 6260377211: the limit, pinned so a reader sees it is a documented
    // limit, not a promise — a transfer shorter than the wake grid that starts and ends between two wakes
    // is never seen busy: no wake pulls the deadline, so no line marks it. Seeing it needs the queue to
    // push, which is out of scope here.
    @Test
    fun `a transfer that starts and ends between two wakes gets no line, a documented limit`() =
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
            runCurrent() // the minute deadline is armed with the queue empty
            advanceTimeBy(1_000)
            runCurrent()
            depth = 3 // a transfer runs from 1 s to 9 s, entirely between the wakes at 0 s and 10 s
            advanceTimeBy(8_000)
            runCurrent()
            depth = 0
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(0, lines.size, "no wake saw the transfer busy, so no deadline was pulled and no line marks it: $lines")
            advanceTimeBy(50_000)
            runCurrent()
            assertEquals(1, lines.size, "only the idle line the arm committed arrives: $lines")
            job.cancelAndJoin()
        }

    // gkrost/unidrive-cli#1213, review 6260377211: the heartbeat survives a throwing supplier — a sample
    // that throws reads as "nothing running" for the deadline decision, and a render whose suppliers throw
    // costs the line, not the loop. No counters, no retries, no new log line: the daemon's own suppliers
    // are non-throwing by construction; this pins the loop against one that is not.
    @Test
    fun `a supplier that throws does not end the health line`() =
        runTest {
            val lines = mutableListOf<String>()
            var depthCalls = 0
            val job: Job =
                DaemonHealthLine(
                    intervalMs = 60_000,
                    activeIntervalMs = DaemonHealthCadence.ACTIVE_MS,
                    scope = backgroundScope,
                    uploadQueueDepth = {
                        depthCalls++
                        if (depthCalls in 2..6) error("queue read failed")
                        0
                    },
                    logLine = { lines += it },
                ).start()
            runCurrent() // the arm reads the queue fine (call 1) and arms the idle minute
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(1, lines.size, "the queue read throws through the five wakes (calls 2 to 6), the armed line at 60 s still comes: $lines")
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(2, lines.size, "the loop is alive: the next idle line comes too: $lines")
            job.cancelAndJoin()
        }
}
