package org.krost.unidrive

/**
 * One page of remote changes. A provider returns one or more pages per [CloudProvider.delta] call; the engine
 * concatenates them until [hasMore] is false.
 *
 * [complete] says whether the provider gathered the whole scope it was asked for; false means it skipped part of the
 * inventory on transient errors (Internxt answering 503 on a subtree). If any page of a full-sync delta is incomplete,
 * the engine must skip the absence-implies-deletion sweep ([SyncEngine.detectMissingAfterFullSync]), or the missing rows
 * would become spurious `DeleteLocal` actions.
 *
 * [unreachableIds] are items the listing returned but could not place in the tree, because a folder above them is
 * permanently gone (404 or 410). They are not deleted: the page is [complete] without them and the absence sweep treats
 * them as present, so a tracked row of theirs is neither reaped nor turned into a local delete. A folder unavailable for
 * a transient reason (5xx, timeout, 429, unreadable answer) is not this: its items are left out and the page is not
 * [complete]. The set also names items of a tree outside the drive (Internxt: a device-backup folder, which has no
 * parent), which the provider keeps out of [items] and out of writes, and items the listing returned but could not read
 * (OneDrive: JSON that does not decode), which are left out of [items]. The engine holds the rows of all of them.
 *
 * [outsideRootIds] are the ids of [unreachableIds] below a folder outside the drive root (a tree of its own, such as a
 * device backup): listed and in place, only not part of the drive. The engine holds their rows like the other
 * unreachable ones and counts them apart. [outsideRootFolders] are the top-level folders of those trees. Neither
 * affects [complete].
 *
 * [skippedPaths] name, in the provider's own path spelling, the entries the listing could not read (a directory or file
 * whose listing or stat failed), so items under them are not in [items] and the page is not [complete]. A skip by
 * policy (a system folder, a link that escapes the root) stays out. Oldest first, capped by the provider (localfs keeps
 * twenty); the engine persists them so the status can name the blocked folder.
 *
 * [heldIdPrefixes] are id prefixes of items whose listing the provider could not read as authoritative (OneDrive's
 * retired shared-with-me listing, which answers empty or fails). The absence sweep keeps every row whose id starts with
 * one of them, as it keeps [unreachableIds], so an unknown listing never reads as "these items are gone", also in a
 * process that has not seen them delivered.
 */
data class DeltaPage(
    val items: List<CloudItem>,
    val cursor: String,
    val hasMore: Boolean,
    val complete: Boolean = true,
    val unreachableIds: Set<String> = emptySet(),
    val outsideRootIds: Set<String> = emptySet(),
    val outsideRootFolders: Set<String> = emptySet(),
    val skippedPaths: List<String> = emptyList(),
    val heldIdPrefixes: Set<String> = emptySet(),
)
