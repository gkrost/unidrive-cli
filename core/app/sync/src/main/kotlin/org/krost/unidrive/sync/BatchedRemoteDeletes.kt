package org.krost.unidrive.sync

import kotlinx.coroutines.CancellationException
import org.krost.unidrive.Capability
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.DeleteRequest
import org.krost.unidrive.sync.model.SyncAction
import org.slf4j.LoggerFactory

/**
 * Pass 1 deletes the remote files of a pass one request at a time, in sequence: 323 files on S3 are 323 round trips in a
 * row, each paying the full latency. A provider that declares [Capability.BatchDelete] takes up to [MAX_RUN] file ids in one
 * [CloudProvider.deleteMany], whose contract keeps every item's own semantics (its refusals, its already-gone shape) and
 * answers one slot per item.
 *
 * Only the remote call moves: [prefetch] asks the provider for the next run of file deletes and keeps one answer per path;
 * [SyncEngine.applyDeleteRemote] then replays the answer where it would have called `deleteById`, so the audit entry, the
 * tombstone, the failure count, the failure journal and the already-gone handling stay the single-item code's own.
 *
 * What never goes into a run: a folder (its delete keeps the live listing proof of what lies below it, gkrost/unidrive-cli#451),
 * a row without a remote id (the path-addressed delete and its collision refusal), and a path a failed move holds back.
 * A run is cut at [MAX_RUN] items so the window between the provider's delete and the rows' tombstones stays small.
 */
internal class BatchedRemoteDeletes(
    private val provider: CloudProvider,
    private val db: StateDatabase,
) {
    private val log = LoggerFactory.getLogger(BatchedRemoteDeletes::class.java)
    private val enabled = Capability.BatchDelete in provider.capabilities()
    private val answers = HashMap<String, Throwable?>()
    private var scannedTo = 0

    /** A pass's apply list starts over: no answer or scan position of an earlier pass counts. */
    fun beginPass() {
        answers.clear()
        scannedTo = 0
    }

    /** The answer for [path]: null when no run asked for it; else the run's error for it, or null inside when it was deleted. */
    class Answer(
        val error: Throwable?,
    )

    fun take(path: String): Answer? = if (answers.containsKey(path)) Answer(answers.remove(path)) else null

    @Suppress("TooGenericExceptionCaught") // a failed batch falls back to the item-by-item path, which reports its own failures
    suspend fun prefetch(
        actions: List<SyncAction>,
        from: Int,
        heldBack: (String) -> Boolean,
    ) {
        if (!enabled || from < scannedTo) return
        if (actions[from] !is SyncAction.DeleteRemote) return
        val run = LinkedHashMap<String, DeleteRequest>()
        var i = from
        while (i < actions.size && run.size < MAX_RUN) {
            val action = actions[i++] as? SyncAction.DeleteRemote ?: break
            if (heldBack(action.path)) continue
            val row = db.getEntry(action.path) ?: continue
            val remoteId = row.remoteId ?: continue
            if (row.isFolder) continue
            run[action.path] = DeleteRequest(remoteId, row.remotePath ?: action.path, isFolder = false)
        }
        scannedTo = i
        if (run.size < 2) return
        val result =
            try {
                provider.deleteMany(run.values.toList())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Batched delete of {} file(s) failed ({}); deleting them one by one", run.size, e.javaClass.simpleName)
                return
            }
        run.keys.forEachIndexed { k, path -> answers[path] = result[k] }
    }

    companion object {
        const val MAX_RUN = 100
    }
}
