package org.krost.unidrive.cli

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
            while (isActive) {
                delayMs(cadence.waitMs())
                logLine(render())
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
 */
class DaemonHealthCadence(
    private val intervalMs: Long,
    private val activeMs: Long = ACTIVE_MS,
    /** The same supplier the line renders the enumeration from; only a running enumeration holds the cadence. */
    private val enumeration: () -> Pair<String, Int?>? = { null },
    /** The same supplier the line renders the queue from; an unknown depth is not work in flight. */
    private val uploadQueueDepth: (suspend () -> Int?) = { null },
) {
    /** The wait before the next line: [activeMs] while something runs, [intervalMs] otherwise. */
    suspend fun waitMs(): Long = if (busy()) activeMs else intervalMs

    internal suspend fun busy(): Boolean = enumeration()?.first == "running" || (uploadQueueDepth() ?: 0) > 0

    companion object {
        /** The cadence while a transfer or an enumeration runs. */
        const val ACTIVE_MS = 10_000L
    }
}
