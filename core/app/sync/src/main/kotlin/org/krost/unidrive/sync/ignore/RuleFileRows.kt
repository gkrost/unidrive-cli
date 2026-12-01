package org.krost.unidrive.sync.ignore

import org.krost.unidrive.sync.PathNormalizer
import org.krost.unidrive.sync.RuleFileRow
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.ruleFileRow
import org.krost.unidrive.sync.ruleFileRows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * gkrost/unidrive-cli#1167: the state rows of a mount's rule files, read once per scan instead of once per folder and name at
 * every probe. [CacheIgnoreSource] asked state.db twice for each rule file absent from the hydration cache, at every scan
 * of every folder it had seen: about 34 reads per finished upload in a long mount.
 *
 * Why this is safe: the tree probes a folder's rule files at most once per scan ([IgnoreTree.revalidate]), so a row
 * written meanwhile is seen at the next scan whichever way it is read. The snapshot is taken at the first question of a
 * scan ([newScan] drops it), and a rule file written through the mount ([ruleFileWritten]) is read live until the next
 * scan, since the tree reads it again at once. A snapshot read that a scan start or a write overtook is not kept, and
 * its asker reads live. A snapshot carries the scan it was read in and a reader takes it only from that scan, so one that
 * a scan start overtook after its last check is never used.
 *
 * @property names the rule file names; any other name is read live.
 * @property load the rows of every rule file, in one read, keyed by logical path (`/a/.unidrive.ignore`).
 * @property live the row of one rule file, read now.
 */
class RuleFileRows(
    private val names: Collection<String>,
    private val load: (names: Collection<String>) -> Map<String, RuleFileRow>,
    private val live: (path: String) -> RuleFileRow?,
    private val beforePublish: () -> Unit = {},
) {
    private class Snapshot(
        val scan: Long,
        val rows: Map<String, RuleFileRow>,
    )

    @Volatile private var snapshot: Snapshot? = null
    private val generation = AtomicLong(0)
    private val scan = AtomicLong(0)
    private val written = ConcurrentHashMap.newKeySet<String>()
    private val loading = Any()

    /** The row of the rule file at logical [path], null when state has none. */
    fun row(path: String): RuleFileRow? {
        val key = PathNormalizer.nfc(path)
        if (key in written || path.substringAfterLast('/') !in names) return live(path)
        val rows = current() ?: loadSnapshot() ?: return live(path)
        return rows[key]
    }

    fun inCloud(path: String): Boolean = row(path)?.inCloud == true

    fun lost(path: String): Boolean = row(path)?.lost == true

    /** A scan starts: every rule file is asked again, so the rows are read again at the first question. */
    fun newScan() {
        scan.incrementAndGet()
        generation.incrementAndGet()
        snapshot = null
        written.clear()
    }

    /** The rule file at logical [path] was written: its row changed now, not at a scan. */
    fun ruleFileWritten(path: String) {
        written.add(PathNormalizer.nfc(path))
        generation.incrementAndGet()
    }

    companion object {
        /** The rows of the rule files [IgnoreTree] reads, from [db]. */
        fun of(db: StateDatabase): RuleFileRows = RuleFileRows(listOf(IgnoreTree.UNIDRIVE_FILE, IgnoreTree.GIT_FILE), db::ruleFileRows, db::ruleFileRow)
    }

    private fun current(): Map<String, RuleFileRow>? = snapshot?.takeIf { it.scan == scan.get() }?.rows

    private fun loadSnapshot(): Map<String, RuleFileRow>? =
        synchronized(loading) {
            current()?.let { return it }
            val before = generation.get()
            val scanBefore = scan.get()
            val rows = load(names)
            if (generation.get() != before) return null
            beforePublish()
            snapshot = Snapshot(scanBefore, rows)
            // A scan start between the check above and the line before this one is caught here, not served.
            if (scan.get() != scanBefore) return null
            rows
        }
}
