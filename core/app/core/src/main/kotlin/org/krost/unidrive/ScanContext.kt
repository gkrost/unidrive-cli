package org.krost.unidrive

/**
 * Resumable-scan plumbing the engine passes to [CloudProvider.delta]. A provider that opts in stages each page
 * through [persistPage], so after a daemon crash mid-scan the next `delta()` gets a [ScanContext] whose
 * [resumeMarker] is the last persisted boundary and whose [resumedItems] are the rows staged before the crash.
 * A provider with no resume story leaves it unset and accumulates in memory.
 *
 * [resumeMarker] is opaque to the engine; the provider parses it back into its pagination cursor (Internxt: the
 * stream offsets or cursors of its listing, and a marker one strategy wrote is never resumed by the other;
 * OneDrive's delta tokens subsume it and it may ignore the marker).
 *
 * [resumedItems] rehydrates the staged rows. Only the cloud-identity fields (id, parentId, name, isFolder, size,
 * modified, hash) are reliable; `path` is a placeholder the provider overwrites when it rebuilds the folder
 * graph. Empty on a fresh scan. It reads the staging chunk by chunk ([stagedRowsOf]) and can be iterated more
 * than once, each pass re-reading the staging, so a provider keeps only what it needs of a row. It is bounded
 * to the rows staged when the pass began: rows [persistPage] stores later are never in it.
 *
 * [persistPage] is called once per fetched page, one page at a time. It MUST be idempotent: a page re-issued
 * after a transient error must not duplicate rows. The engine backs it with one SQLite transaction, so staged
 * rows and the marker advance atomically.
 *
 * [scopeRoots] are the remote subtrees the profile tracks; empty means the whole drive. A full enumeration
 * (cursor = null) may enumerate just these roots. A provider that cannot enumerate a subtree ignores it and the
 * engine filters the result.
 *
 * [creatableRoots] are the scope roots the engine may create: each is a folder in the local sync root with no
 * state.db row at or below it that a remote item backs. A provider that cannot find one of them on the remote
 * lists it as an empty folder instead of failing, and the engine creates it from the local side. A missing
 * scope root outside this set still fails the listing (the typo case: neither side has the folder).
 *
 * [readOnly] marks a preview (dry-run): the provider may read the remote and use its credentials but must leave
 * no persistent side effect, such as a "delta seen" marker. The engine's own state.db writes go to a throwaway
 * copy.
 *
 * [onProgress] receives a long full listing's progress. It may be called from several coroutines, after every
 * page or folder, so it must stay cheap; the receiver throttles. Providers that cannot tell leave it uncalled.
 *
 * [trackedRow] answers, from state.db, the row the engine tracks for a remote id: [CloudItem.id],
 * [CloudItem.name] (the last segment of its path), [CloudItem.parentId] (the remote id of the folder row above
 * it; null at the top of the drive), [CloudItem.isFolder], [CloudItem.modified], and [CloudItem.trashed] for a
 * row in the trash namespace. The answer is null when state.db has no live row for the id, or one the engine
 * cannot vouch for (the folder above is untracked, or is the root of the trash namespace). It is what the
 * engine knew after its last pass: a provider that uses it to skip asking the remote about an unchanged folder
 * must check it against what the pass delivers and ask the remote where they disagree. It is offered on every
 * gather; a full listing does not use it for its items, but may use it to break a tie as the gather's winner
 * rule does (which of two live folders of one name a scope root names).
 *
 * [stagedPage] reads the staged rows back a page at a time: up to `limit` rows whose id sorts after `afterId`
 * (null: from the first), in id order, the same rows with the same limits as [resumedItems]. A provider that
 * stages each page of a long listing and releases it can hand the listing over in bounded chunks through this.
 * Null when the engine keeps no staging for the pass (a preview, a test's context): the provider then holds
 * what it needs.
 *
 * [backups] is true when the engine shows the account's backups under a read-only folder of its own: a provider
 * that declares [Capability.Backups] then lists the backup devices' items, each marked [CloudItem.backup] with
 * its path below the device (`/<device>/...`), and the device folders themselves. False leaves them out.
 */
data class ScanContext(
    val resumeMarker: String?,
    val resumedItems: Iterable<CloudItem>,
    val persistPage: suspend (items: List<CloudItem>, marker: String) -> Unit,
    val scopeRoots: List<String> = emptyList(),
    val creatableRoots: Set<String> = emptySet(),
    val readOnly: Boolean = false,
    val onProgress: ((ScanProgress) -> Unit)? = null,
    val trackedRow: ((remoteId: String) -> CloudItem?)? = null,
    val stagedPage: ((afterId: String?, limit: Int) -> List<CloudItem>)? = null,
    val backups: Boolean = false,
)

/**
 * One progress report of a running listing. [items] is what has been gathered so far. The folder counts
 * describe a folder walk and stay null otherwise: [foldersDone] folders listed or skipped, [foldersKnown]
 * folders discovered so far (a lower bound), [foldersSkipped] folders that failed and were skipped. [listing]
 * names the strategy, [LISTING_ACCOUNT], [LISTING_CURSOR] or [LISTING_TREE].
 *
 * [pathsTotal] and [pathsDone] describe the step after the listing: item paths are resolved, and folders the
 * listing did not return but some item hangs below are fetched one by one. [pathsTotal] is the number of such
 * folders known so far (it can grow when a fetched folder hangs below another missing one), [pathsDone] how
 * many are resolved. A report that names [pathsTotal] says the listing is over: [items] no longer rises. Null
 * for a report from the listing.
 */
data class ScanProgress(
    val items: Int,
    val foldersDone: Int? = null,
    val foldersKnown: Int? = null,
    val foldersSkipped: Int? = null,
    val listing: String? = null,
    val pathsDone: Int? = null,
    val pathsTotal: Int? = null,
) {
    companion object {
        /** Account-wide offset pagination. */
        const val LISTING_ACCOUNT: String = "account"

        /** Account-wide cursor pagination: each stream resumes from the cursor of its last page. */
        const val LISTING_CURSOR: String = "cursor"

        /** Folder-by-folder walk of the tree. */
        const val LISTING_TREE: String = "tree"
    }
}
