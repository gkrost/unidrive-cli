package org.krost.unidrive.hydration

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.sync.ACCESS_TIME_PRECISION_MS
import org.krost.unidrive.sync.HydrationStatsSummary
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.hydrationStatsSummary
import org.krost.unidrive.sync.noteHydrationAccesses
import org.krost.unidrive.sync.recordHydrationPlacement
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("org.krost.unidrive.hydration.HydrationStats")

/**
 * gkrost/unidrive-cli#606: the write half of the `hydration_stats` table (the columns' semantics are the store's,
 * see [org.krost.unidrive.sync.recordHydrationPlacement]). Placements are recorded at once — one write per
 * placement, and a placement is the download it rode in on. The access times are only accumulated in memory: the
 * named risk of the issue is write amplification on reads, so the pending map is drained to one database write
 * per [flushIntervalMs], at the minute precision the times are kept at, by a sweep that starts with the first
 * access and stops with the scope it was given (the daemon's upload scope, so a stop cancels and joins it before
 * state.db closes). At most one window of access times is lost to a stop; the table itself survives the daemon.
 *
 * The aggregate for the `cache` member of `daemon.status` is refreshed after every flush, never read on the
 * status path: a status reply must not wait on state.db (the reason `uploadHealthSnapshot` is cached the same
 * way). [flush] is also called directly, by tests and by a caller that wants the pending times on file at once.
 */
class HydrationStats(
    private val db: StateDatabase,
    private val scope: CoroutineScope,
    private val flushIntervalMs: Long,
) {
    /** The accesses since the last flush: path to the newest epoch ms seen (a merge keeps the newer). */
    private val pending = ConcurrentHashMap<String, Long>()

    private val loopStarted = AtomicBoolean(false)

    /** The reading [db.hydrationStatsSummary] gave last, null before the first one: what `cacheHealth` reports. */
    @Volatile
    internal var summary: HydrationStatsSummary? = null
        private set

    /** How many access batches went to the database so far: the write-amplification guard counts them. */
    @Volatile
    internal var accessBatches = 0
        private set

    /** The kinds a placement names, for the table's `last_type`: the download the placement rode in on. */
    companion object {
        // The kinds live with the table's semantics (org.krost.unidrive.sync); these keep the mount's names.
        internal const val PLACED_BY_READ = org.krost.unidrive.sync.PLACED_BY_READ // a cold open_read's download
        internal const val PLACED_BY_HYDRATE = org.krost.unidrive.sync.PLACED_BY_HYDRATE // the hydrate verb's download

        /** The production sweep interval: one flush a minute, the precision the access time is kept at. */
        const val DEFAULT_FLUSH_MS = ACCESS_TIME_PRECISION_MS
    }

    /**
     * The path was opened, served or written through the mount: the access time is remembered, and the sweep
     * starts once. Nothing touches the database here — this runs on every read.
     */
    fun access(path: String) {
        pending.merge(path, System.currentTimeMillis()) { kept, arrived -> maxOf(kept, arrived) }
        startSweep()
    }

    /**
     * The engine placed content at [path] by a download of kind [type]. One small write, as the download itself
     * was; a failure of the telemetry never fails the read it rode in on — logged, and the next placement writes
     * its own row (the upsert keeps the row's `first` and raises its `count`).
     */
    @Suppress("TooGenericExceptionCaught") // whatever the write fails on, the read it rode in on must not fail with it
    fun placement(
        path: String,
        type: String,
    ) {
        try {
            db.recordHydrationPlacement(path, type)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("recording the placement of {} failed ({}); the next placement reports the row", LogPath.of(path), e.javaClass.simpleName)
            log.debug("recording the placement of {} failed ({}); the next placement reports the row", path, e.toString())
        }
    }

    /** Drains the pending accesses into one database write and refreshes the summary. Failures are retried by the next flush. */
    @Suppress("TooGenericExceptionCaught") // whatever the flush fails on, the next window tries again
    fun flush() {
        val drained = LinkedHashMap<String, Long>()
        for ((path, at) in pending) {
            if (pending.remove(path, at)) drained[path] = at
        }
        if (drained.isNotEmpty()) {
            try {
                db.noteHydrationAccesses(drained)
                accessBatches += 1
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("flushing {} access time(s) failed; they are tried again next flush", drained.size, e)
                // The times go back in: a lost window is one thing, a silently dropped report another.
                drained.forEach { (path, at) -> pending.merge(path, at) { kept, arrived -> maxOf(kept, arrived) } }
            }
        }
        summary = runCatching { db.hydrationStatsSummary() }.getOrNull()
    }

    private fun startSweep() {
        if (flushIntervalMs <= 0) return // tests drive [flush] themselves
        if (!loopStarted.compareAndSet(false, true)) return
        scope.launch {
            while (isActive) {
                delay(flushIntervalMs)
                flush()
            }
        }
    }
}
