package org.krost.unidrive.sync

import kotlinx.coroutines.CancellationException
import org.krost.unidrive.Capability
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.DeleteRequest
import org.krost.unidrive.TypedDeleteProvider
import org.krost.unidrive.sync.model.SyncAction
import org.slf4j.LoggerFactory

/**
 * Pass 1 deletes the remote files of a pass one request at a time, in sequence: 323 files on S3 are 323 round trips in a
 * row, each paying the full latency. A provider that declares [Capability.BatchDelete] takes up to [MAX_RUN] file ids in one
 * [CloudProvider.deleteMany], whose contract keeps every item's own semantics (its refusals, its already-gone shape) and
 * answers one slot per item.
 *
 * Only the remote call moves: [prefetch] asks the provider for the next run of file deletes and keeps one answer per path;
 * [delete] then replays the answer where the engine would have called `deleteById`, so the audit entry, the
 * tombstone, the failure count, the failure journal and the already-gone handling stay the single-item code's own.
 *
 * What never goes into a run: a folder (its delete keeps the live listing proof of what lies below it, gkrost/unidrive-cli#451),
 * a row without a remote id (the path-addressed delete and its collision refusal), and a path a failed move holds back.
 * A run is cut at [MAX_RUN] items so the window between the provider's delete and the rows' tombstones stays small.
 *
 * A run dispatched ahead of the loop outlives the row that asked for it: a pass that stops early (the hard failure cap, an
 * auth failure) holds answers for rows its loop never reached, and the provider has already deleted those files.
 * [settlePending] replays each through the engine's single-item path so the tombstone and the audit entry land anyway, and
 * [endPass] — called when the pass's apply loop is over — drops the apply list and every cached answer, so no state outlives
 * the pass, batching provider or not (gkrost/unidrive-cli#1402).
 */
internal class BatchedRemoteDeletes(
    private val provider: CloudProvider,
    private val db: StateDatabase,
) {
    private val log = LoggerFactory.getLogger(BatchedRemoteDeletes::class.java)
    private val enabled = Capability.BatchDelete in provider.capabilities()
    private val answers = HashMap<String, Throwable?>()
    private var scannedTo = 0
    private var pass: List<SyncAction>? = null

    /**
     * The id-addressed delete of the file or folder at [pass1]`[idx]`, which is a DeleteRemote: the answer its run got from the
     * provider's batch (thrown as the single delete would have thrown it), else the delete itself. [pass1] is the pass's apply
     * list, [failedMoves] the move sources this pass failed (a path below one is held back and never joins a run).
     */
    suspend fun delete(
        pass1: List<SyncAction>,
        idx: Int,
        failedMoves: List<String>,
        remoteId: String,
        remotePath: String,
        isFolder: Boolean,
    ) {
        val path = (pass1[idx] as SyncAction.DeleteRemote).path
        prefetch(pass1, idx) { held -> failedMoves.any { it == held || it.startsWith("$held/") } }
        if (answers.containsKey(path)) {
            answers.remove(path)?.let { throw it }
        } else if (provider is TypedDeleteProvider) {
            provider.deleteById(remoteId, remotePath, isFolder)
        } else {
            provider.deleteById(remoteId, remotePath)
        }
    }

    /**
     * The answers a stopped pass left behind, handed to [settleRow] in pass order: the engine settles each at the row's own
     * index through [delete], whose replay is the answer alone — the row sits behind the scan, so the prefetch there is a
     * no-op and nothing new is asked of the provider, and a row the loop already settled has no cached answer left, so it is
     * never settled twice. What the caller records for a settled row must not feed the failure streak that stopped the pass.
     * A pass whose apply list is not the one runs were dispatched for has nothing to settle.
     */
    suspend fun settlePending(
        pass1: List<SyncAction>,
        settleRow: suspend (SyncAction.DeleteRemote, Int) -> Unit,
    ) {
        if (pass1 !== pass) return
        pass1.forEachIndexed { idx, action ->
            if (action is SyncAction.DeleteRemote && answers.containsKey(action.path)) settleRow(action, idx)
        }
        endPass()
    }

    /** The pass's apply list and every cached answer outlive no pass — batching provider or not (gkrost/unidrive-cli#1402). */
    fun endPass() {
        pass = null
        answers.clear()
        scannedTo = 0
    }

    @Suppress("TooGenericExceptionCaught") // a failed batch falls back to the item-by-item path, which reports its own failures
    private suspend fun prefetch(
        actions: List<SyncAction>,
        from: Int,
        heldBack: (String) -> Boolean,
    ) {
        if (actions !== pass) {
            pass = actions
            answers.clear()
            scannedTo = 0
        }
        if (!enabled || from < scannedTo) return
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
