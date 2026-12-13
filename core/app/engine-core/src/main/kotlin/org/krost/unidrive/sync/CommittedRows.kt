package org.krost.unidrive.sync

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The dead/live gauge as last committed, for a status read on another thread (gkrost/universal-drive-core#1503). The
 * counters ([StateDatabase.getEntryCount], [StateDatabase.deadEntryCount]) are the writer's: inside a transaction they
 * already hold rows a rollback takes back, and asking them waits for the monitor, which a [StateDatabase.batch] holds to
 * its end. So the writer hands the pair over here whenever it is out of a transaction after a write
 * ([publishCommittedRows]), and a status read takes it without the monitor.
 *
 * Each pair is stamped with the `PRAGMA data_version` of a probe, a read-only connection of its own that runs nothing
 * else: the value moves with every commit to the file by any other connection, the writer's included. A read that finds
 * the stamp current has the rows of the last commit. One that does not (a commit not published yet, another process's
 * write) counts on a reader, which sees the last commit too, and publishes that count when no commit came in between.
 * The first [read] opens the probe; until then the writer publishes nothing, so a command that never asks opens no
 * connection for it. Where the database has no readers (in memory, a snapshot, read-only, not WAL) there is no probe
 * either: [read] answers null and the caller asks the counters.
 */
internal class CommittedRows(
    private val hasReaders: () -> Boolean,
    private val openProbe: () -> CachingConnection,
) {
    private class Published(
        val gauge: DeadLiveGauge,
        val version: Long,
    )

    private val published = AtomicReference<Published?>(null)
    private var probe: CachingConnection? = null // guarded by this

    /** Set by every write ([StateDatabase.beginWrite]) and cleared by the publish after it; guarded by the database's monitor. */
    internal var written = false

    /** How many reads counted on a reader because the stamp was not current: what a test counts. */
    internal val scans = AtomicInteger()

    // The probe's `data_version`; null where the database has no readers, or when there is no probe yet and [open] is false.
    private fun version(open: Boolean): Long? =
        synchronized(this) {
            val c = probe ?: if (open && hasReaders()) openProbe().also { probe = it } else return null
            c.createStatement().use { st -> st.executeQuery("PRAGMA data_version").use { rs -> rs.next(); rs.getLong(1) } }
        }

    /**
     * The writer, with its monitor held and no transaction open: [count] is the pair as committed. The stamp is read
     * first, so a commit of another connection that [count] already sees moves the probe past it: never a stamp newer
     * than its pair.
     */
    fun publish(count: () -> DeadLiveGauge) {
        val version = version(open = false) ?: return
        published.set(Published(count(), version))
    }

    /** The pair as last committed, from [scan] (a read on a reader) when no published one is current; null without readers. */
    fun read(scan: () -> DeadLiveGauge): DeadLiveGauge? {
        val last = published.get()
        val version = version(open = true) ?: return null
        if (last != null && last.version == version) return last.gauge
        scans.incrementAndGet()
        val gauge = scan()
        if (version(open = true) == version) published.compareAndSet(last, Published(gauge, version))
        return gauge
    }

    /** The readers are closing: the probe goes with them, and with it every stamp it gave. */
    fun close() =
        synchronized(this) {
            probe?.close()
            probe = null
            published.set(null)
        }
}

/**
 * Hands the counters to [StateDatabase.committedRows] after a write, once the writer has no transaction open: the
 * outermost call that holds the monitor does on its way out. Inside a transaction ([StateDatabase.batch],
 * [StateDatabase.beginBatch]) the counters hold rows that are not committed; its commit or rollback publishes. A failure
 * leaves the last pair, whose stamp then no longer matches, so the next status read counts on a reader.
 */
internal fun StateDatabase.publishCommittedRows() {
    val rows = committedRows
    if (!rows.written) return
    runCatching {
        if (conn.isClosed || !conn.autoCommit) return
        rows.written = false
        rows.publish { DeadLiveGauge(getEntryCount().toLong(), deadEntryCount()) }
    }
}
