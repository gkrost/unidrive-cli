package org.krost.unidrive.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory

/**
 * The daemon's periodic health line (archive#891): one INFO line every [intervalMs] in the shared unidrive.log with the
 * heap (used/committed/max from `MemoryMXBean`), the GC count and time, the thread count, and — through the
 * suppliers the runtime wires — the enumeration state and items and the upload queue depth, all in `key=value`
 * form so a long scan's memory need is visible while it happens and a shared log splits per field without a
 * status call. No paths, no names. Cancelled with the serve scope at shutdown; nothing is logged at start.
 *
 * With [activeIntervalMs] set, the wait between lines is shorter while a transfer or an enumeration runs —
 * the [DaemonHealthCadence]; the interval itself is never a client setting.
 */
class DaemonHealthLine(
    private val intervalMs: Long,
    private val scope: CoroutineScope,
    /** The enumeration's state name and item count (items null when unknown), or null to leave both fields out. */
    private val enumeration: () -> Pair<String, Int?>? = { null },
    /** The upload queue depth, or null to leave the field out. */
    private val uploadQueueDepth: (suspend () -> Int?) = { null },
    /** The sink of the rendered line; production logs it at INFO. */
    private val logLine: (String) -> Unit = { log.info("{}", it) },
    /** The wait between lines; virtual time in tests. */
    private val delayMs: suspend (Long) -> Unit = { delay(it) },
    /** The cadence while a transfer or an enumeration runs; null keeps one fixed [intervalMs]. */
    private val activeIntervalMs: Long? = null,
) {
    fun start(): Job =
        scope.launch {
            val cadence = DaemonHealthCadence(intervalMs, activeIntervalMs ?: intervalMs, enumeration, uploadQueueDepth)
            val pollMs = cadence.pollMs()
            cadence.arm()
            while (isActive) {
                delayMs(pollMs)
                try {
                    if (cadence.lineDue()) logLine(render())
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // a render whose suppliers throw costs the line, not the loop; the deadline decision
                    // already reads a throwing sample as "nothing running" (busy)
                }
            }
        }

    internal suspend fun render(): String {
        val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
        var gcCount = 0L
        var gcTimeMs = 0L
        for (gc in ManagementFactory.getGarbageCollectorMXBeans()) {
            gcCount += gc.collectionCount
            gcTimeMs += gc.collectionTime
        }
        return buildString {
            append("health")
            append(" heap_used_mib=").append(heap.used / MIB)
            append(" heap_committed_mib=").append(heap.committed / MIB)
            append(" heap_max_mib=").append(heap.max / MIB)
            append(" gc_count=").append(gcCount)
            append(" gc_time_ms=").append(gcTimeMs)
            append(" threads=").append(ManagementFactory.getThreadMXBean().threadCount)
            enumeration()?.let { (state, items) ->
                append(" enumeration=").append(state)
                items?.let { append(" items=").append(it) }
            }
            uploadQueueDepth()?.let { append(" upload_queue=").append(it) }
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(DaemonHealthLine::class.java)
        private const val MIB = 1024L * 1024L
    }
}

/**
 * The cadence of the health line (gkrost/unidrive-cli#1213): [activeMs] while a transfer or an enumeration runs —
 * the upload queue holds pending uploads, or the enumeration the line renders is `running` — and [intervalMs]
 * otherwise, so heap, GC and the queue depth can be laid under a throughput curve while a transfer happens.
 * Neither interval is a client setting: the daemon starts the line itself, or not at all (interval 0 starts none).
 * [activeMs] must be above zero and not above [intervalMs]: a shorter one spins the wake grid, a longer one
 * inverts the cadence — rarer lines while busy than idle. Documented only: the value is a constant here and a
 * hard-coded interval in production, and this repository adds no runtime check for a state that cannot be reached.
 *
 * The line loop wakes on [pollMs] — the shorter of the two cadences — instead of sleeping a whole wait, and
 * [lineDue] decides per wake whether a line is due. A deadline is armed from the state at [arm] and re-armed
 * from the state at each line, but a wait is never lengthened: work discovered inside a committed idle wait
 * pulls the deadline to [activeMs], so work that is still running at a later wake gets its line within one
 * active interval (review 6258046589 on gkrost/unidrive-cli#1398). A transfer that starts and ends between
 * two wakes — shorter than the grid itself — still gets none; seeing it needs the queue to push, which is
 * out of scope here. A deadline already armed at the active cadence runs its course once after a drain,
 * like any committed wait. Deadlines count wakes, not elapsed time: each wake takes one [pollMs] off the
 * deadline, so a late wake stretches the interval between two lines (a line is late, never skipped or
 * doubled), and an interval that is not a whole multiple of [pollMs] lands its line up to one poll late;
 * the production intervals are whole multiples. A sample that throws reads as "nothing running" and costs
 * the wake, not the loop.
 */
class DaemonHealthCadence(
    private val intervalMs: Long,
    private val activeMs: Long = ACTIVE_MS,
    /** The same supplier the line renders the enumeration from; only a running enumeration holds the cadence. */
    private val enumeration: () -> Pair<String, Int?>? = { null },
    /** The same supplier the line renders the queue from; an unknown depth is not work in flight. */
    private val uploadQueueDepth: (suspend () -> Int?) = { null },
) {
    private var dueInMs = 0L

    private var dueAtActiveCadence = false

    /** The wake grid: the shorter cadence, so work inside a wait is seen within one active interval. */
    fun pollMs(): Long = minOf(intervalMs, activeMs)

    /**
     * Samples the signals once before the loop and arms the first deadline — the sample the old one-shot
     * cadence made when the first wait began. No line.
     */
    suspend fun arm() {
        val busy = busy()
        dueInMs = if (busy) activeMs else intervalMs
        dueAtActiveCadence = busy
    }

    /**
     * One wake after [pollMs]: samples the signals once and answers whether a line is due now. Busy work
     * discovered while an idle deadline runs pulls it to [activeMs] (shorter only); otherwise the deadline
     * runs down one wake. At a due deadline the line is due and the next deadline arms from the state now.
     */
    suspend fun lineDue(): Boolean {
        val busy = busy()
        if (busy && !dueAtActiveCadence) {
            dueAtActiveCadence = true
            dueInMs = minOf(dueInMs, activeMs)
        } else {
            dueInMs -= pollMs()
        }
        if (dueInMs > 0) return false
        dueInMs = if (busy) activeMs else intervalMs
        dueAtActiveCadence = busy
        return true
    }

    internal suspend fun busy(): Boolean =
        try {
            enumeration()?.first == "running" || (uploadQueueDepth() ?: 0) > 0
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // a sample that throws reads as "nothing running": the deadline decision must not die with the supplier
            false
        }

    companion object {
        /** The cadence while a transfer or an enumeration runs. */
        const val ACTIVE_MS = 10_000L
    }
}
