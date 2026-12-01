package org.krost.unidrive.sync

import kotlinx.coroutines.CancellationException
import org.krost.unidrive.Capability
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.sync.model.SyncAction
import org.krost.unidrive.sync.model.SyncEntry
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * gkrost/unidrive-cli#575: for a provider that declares [Capability.ImplicitFolders] (S3: a folder is a key prefix), a folder
 * that gets an upload in the same pass needs no folder object of its own, and a request per folder is what a tree of ten
 * thousand folders would cost. The engine therefore does not create such a folder ([defer]) and keeps no row for it, so a pass
 * that stops early leaves nothing behind that a later listing would read as a remote deletion. At the end of the pass
 * ([finish]) a deferred folder with an item below it gets its row; one without (its uploads failed) is created as before, so
 * an empty folder is never invisible to another client.
 */
@Suppress("TooGenericExceptionCaught") // a failed folder write is logged and planned again, never a failed pass
class ImplicitFolders {
    private val log = LoggerFactory.getLogger(ImplicitFolders::class.java)
    private var implied: Set<String> = emptySet()
    private var uploads: List<SyncAction.Upload> = emptyList()
    private var creates: List<SyncAction.CreateRemoteFolder> = emptyList()
    private val deferred = ConcurrentHashMap<String, SyncAction.CreateRemoteFolder>()

    /** Plans the pass: the remote folders that lie above an upload. A refresh moves no bytes, so nothing is implied there. */
    fun plan(
        provider: CloudProvider,
        actions: List<SyncAction>,
        skipTransfers: Boolean,
    ) {
        deferred.clear()
        uploads = actions.filterIsInstance<SyncAction.Upload>()
        creates = actions.filterIsInstance<SyncAction.CreateRemoteFolder>()
        implied =
            if (skipTransfers || Capability.ImplicitFolders !in provider.capabilities()) {
                emptySet()
            } else {
                uploads.flatMapTo(HashSet()) { ancestors(it.remoteTarget ?: it.path) }
            }
    }

    /** True when [action]'s folder is left to its upload: nothing is created and no row is written for it now. */
    fun defer(action: SyncAction.CreateRemoteFolder): Boolean {
        val remote = normal(action.remoteTarget ?: action.path)
        if (remote !in implied) return false
        deferred[remote] = action
        return true
    }

    /** The end of the pass: rows for the deferred folders that hold an item, the folder itself for those that do not. */
    suspend fun finish(
        provider: CloudProvider,
        db: StateDatabase,
        placeholder: PlaceholderManager,
    ) {
        val written = HashSet<String>()
        for ((remote, action) in deferred.entries.sortedByDescending { it.key.count { c -> c == '/' } }) {
            try {
                val holdsItem = written.any { it.startsWith("$remote/") } || holdsItem(remote, db)
                val item = if (holdsItem) provider.implicitFolder(remote) else provider.createFolder(remote).also { written += remote }
                db.upsertEntry(row(action, item, placeholder))
                db.clearPendingLocal(action.path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("#575: folder {} not recorded, the next pass plans it again: {}: {}", remote, e.javaClass.simpleName, e.message)
            }
        }
        deferred.clear()
    }

    /**
     * #575: deleting the last file of a folder removes the folder from the bucket when it was only implied. A folder the user
     * still has locally (and the row of which is a folder) gets its own object then, instead of reading as deleted remotely.
     */
    suspend fun keepEmptied(
        provider: CloudProvider,
        actions: List<SyncAction>,
        db: StateDatabase,
        placeholder: PlaceholderManager,
    ) {
        if (Capability.ImplicitFolders !in provider.capabilities()) return
        val dirs =
            actions
                .filterIsInstance<SyncAction.DeleteRemote>()
                .flatMap { ancestors(it.path) }
                .distinct()
                .sortedByDescending { it.count { c -> c == '/' } }
        for (dir in dirs) {
            if (db.getEntry(dir)?.isFolder != true || !Files.isDirectory(placeholder.resolveLocal(dir))) continue
            try {
                if (provider.listChildren(dir).none { !it.deleted }) provider.createFolder(dir)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("#575: could not keep the emptied folder {}: {}: {}", dir, e.javaClass.simpleName, e.message)
            }
        }
    }

    // An upload or a folder the plan put below [remote], whose row says it reached the cloud.
    private fun holdsItem(
        remote: String,
        db: StateDatabase,
    ): Boolean =
        uploads.any { normal(it.remoteTarget ?: it.path).startsWith("$remote/") && !db.getEntry(it.path)?.remoteId.isNullOrEmpty() } ||
            creates.any { normal(it.remoteTarget ?: it.path).startsWith("$remote/") && !db.getEntry(it.path)?.remoteId.isNullOrEmpty() }

    private fun row(
        action: SyncAction.CreateRemoteFolder,
        item: CloudItem,
        placeholder: PlaceholderManager,
    ) = SyncEntry(
        path = action.path,
        remotePath = action.remoteTarget,
        remoteId = item.id,
        remoteHash = null,
        remoteSize = 0,
        remoteModified = item.modified,
        localMtime = Files.getLastModifiedTime(placeholder.resolveLocal(action.path)).toMillis(),
        localSize = 0,
        isFolder = true,
        isPinned = false,
        isHydrated = true,
        lastSynced = Instant.now(),
    )

    private fun normal(path: String) = "/" + path.trim('/')

    // "/a/b/c.txt" -> "/a/b", "/a"; the sync root is never one.
    private fun ancestors(path: String): List<String> {
        val out = mutableListOf<String>()
        var current = normal(path)
        while (true) {
            val slash = current.lastIndexOf('/')
            if (slash <= 0) break
            current = current.substring(0, slash)
            out += current
        }
        return out
    }
}
