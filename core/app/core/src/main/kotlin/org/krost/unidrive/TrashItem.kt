package org.krost.unidrive

/**
 * One item of a provider's own trash, as [CloudProvider.listTrash] answers it. [id] is the provider's
 * own word for the item and is what [CloudProvider.purgeTrash] takes back; the rest is display material for the
 * operator. [sizeBytes] and [deletedAtMs] are null when the provider does not report them (Internxt reports no
 * size for folders).
 *
 * [originalParentId] is the folder the item was trashed from, and [originalParentLive] whether that folder is live
 * (not itself trashed or gone): false refuses a restore with [TrashRestoreOutcome.ParentGone] before any call, null means
 * the provider's listing does not say and its own restore answers for the parent.
 *
 * [originalPath] is where the item was trashed from (the full path it had, name included). [CloudProvider.listTrash] leaves
 * it null (the listing names the folder by id, and a path costs a lookup per folder); [CloudProvider.resolveTrashPaths]
 * fills it, null still where the provider cannot name the path.
 */
data class TrashItem(
    val id: String,
    val isFolder: Boolean,
    val name: String,
    val sizeBytes: Long? = null,
    val deletedAtMs: Long? = null,
    val originalParentId: String? = null,
    val originalParentLive: Boolean? = null,
    val originalPath: String? = null,
)

/** What [CloudProvider.emptyTrash] did: the deletion ran inline, or the provider only enqueued it. */
enum class TrashEmptyOutcome {
    /** The provider reports the trash emptied. */
    Completed,

    /** The provider enqueued the deletion and answers before it has run; the quota follows when it finishes. */
    Queued,
}

/**
 * What [CloudProvider.purgeTrash] did with the items it was given: [purged] are the ones it deleted for good, [skipped]
 * the ones that were no longer in the provider's trash when it looked again right before the delete (restored, or
 * purged elsewhere since the caller's listing) and were left alone. An item that was skipped was not deleted. Where a
 * delete answer was ambiguous (Internxt's 500/502/504) and the item was gone from the trash at the next look, it is
 * counted as purged, though it may also have been restored during the wait before that look.
 */
data class TrashPurgeOutcome(
    val purged: List<TrashItem>,
    val skipped: List<TrashItem>,
)
