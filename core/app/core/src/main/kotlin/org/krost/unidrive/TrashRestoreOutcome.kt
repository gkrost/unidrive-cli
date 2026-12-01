package org.krost.unidrive

/** What a restore from the provider's own trash did (#664); every refusal leaves the item where it was. */
sealed class TrashRestoreOutcome {
    /** The wire word of the outcome, the `result` or `error` of the CLI's and the IPC verb's replies. */
    abstract val wire: String

    /** The item is back in the folder it was trashed from, at [path] (null when the provider cannot name the path). */
    data class Restored(
        val path: String?,
    ) : TrashRestoreOutcome() {
        override val wire: String get() = "restored"
    }

    /** The folder the item was trashed from is trashed itself, or gone: nothing is restored anywhere else. */
    data object ParentGone : TrashRestoreOutcome() {
        override val wire: String get() = "parent_gone"
    }

    /** A live item of the same name is in the folder the item was trashed from. */
    data object NameTaken : TrashRestoreOutcome() {
        override val wire: String get() = "name_taken"
    }

    /** The provider's trash does not hold the item (never did, restored already, or deleted for good). */
    data object NotInTrash : TrashRestoreOutcome() {
        override val wire: String get() = "not_in_trash"
    }

    /** The provider cannot restore from its trash ([Capability.RemoteTrashRestore] is not declared). */
    data object Unsupported : TrashRestoreOutcome() {
        override val wire: String get() = "unsupported"
    }
}

/**
 * #664: restore the item [id] of [provider]'s own trash to the folder it was trashed from. The checks are the engine's, not
 * the provider's: the item must be in the trash listing now ([TrashRestoreOutcome.NotInTrash] otherwise; Internxt answers a
 * live item's "restore" with the 409 of a taken name), and the folder it came from must not be known as trashed or gone
 * ([TrashRestoreOutcome.ParentGone]), so a restore never lands where nobody can reach it.
 *
 * A provider that declares [Capability.RemoteTrashRestore] without [Capability.RemoteTrash] has no listing to check against
 * (OneDrive: Graph restores an item by its id and offers no list of the recycle bin). The id is then handed to the provider
 * as it is, as an item that says nothing but its id, and the provider's own answer decides `not_in_trash`, `parent_gone` and
 * `name_taken`; the id is one the caller knows from the provider's own record of a delete.
 */
suspend fun restoreTrashItem(
    provider: CloudProvider,
    id: String,
): TrashRestoreOutcome {
    val capabilities = provider.capabilities()
    if (Capability.RemoteTrashRestore !in capabilities) return TrashRestoreOutcome.Unsupported
    if (Capability.RemoteTrash !in capabilities) return provider.restoreTrash(TrashItem(id = id, isFolder = false, name = ""))
    val item = provider.listTrash().singleOrNull { it.id == id } ?: return TrashRestoreOutcome.NotInTrash
    if (item.originalParentLive == false) return TrashRestoreOutcome.ParentGone
    return provider.restoreTrash(item)
}
