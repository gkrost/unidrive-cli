package org.krost.unidrive

/**
 * Sealed hierarchy of provider capabilities. Each [CloudProvider] declares which
 * capabilities it actually supports via [CloudProvider.capabilities]; callers can
 * pattern-match on [CapabilityResult.Unsupported] to distinguish "feature not
 * supported by this adapter" from a successful-but-empty result.
 *
 * See ADR-0005 / UD-301.
 */
sealed class Capability {
    object Delta : Capability()

    object DeltaShared : Capability()

    object Share : Capability()

    object ListShares : Capability()

    object RevokeShare : Capability()

    object VerifyItem : Capability()

    object QuotaExact : Capability()

    object FastBootstrap : Capability()

    /** The provider can delete an item for good, bypassing its trash ([CloudProvider.deletePermanently]). */
    object PermanentDelete : Capability()

    /**
     * The provider exposes its own trash to the engine: [CloudProvider.listTrash] answers it, [CloudProvider.emptyTrash]
     * empties it and [CloudProvider.purgeTrash] purges items from it for good (#500). Not the local trash emulation of
     * `TrashManager` — that one every provider has by construction.
     */
    object RemoteTrash : Capability()

    /**
     * #664: the provider puts an item of its own trash back where it was trashed from ([CloudProvider.restoreTrash]).
     * Declared beside [RemoteTrash], whose listing names the items. A provider with no listing of its trash (OneDrive: Graph
     * restores by id and lists nothing) declares this alone: [restoreTrashItem] then hands the caller's id to the provider
     * unchecked, and the provider answers `NotInTrash` itself.
     */
    object RemoteTrashRestore : Capability()

    /**
     * The provider tells the items of the account's backup devices apart ([CloudItem.backup]) and lists them, marked, when
     * the engine asks for them ([ScanContext.backups]); without the question it leaves them out of every listing.
     */
    object Backups : Capability()

    /**
     * #575: the provider has no folder objects of its own: a folder exists as long as an item lies below it (S3 keys). The
     * engine then skips the `createFolder` of a folder that gets an upload in the same pass, and the provider reports it
     * ([CloudProvider.implicitFolder]) without a request. A folder still empty at the end of the pass gets its
     * [CloudProvider.createFolder], so an empty folder is never invisible to another client.
     */
    object ImplicitFolders : Capability()

    /**
     * #972: the provider deletes many items by cloud id in fewer requests than one per item: [CloudProvider.deleteMany] is its
     * own batch, not the default loop. Without it `deleteMany` still works, item by item.
     */
    object BatchDelete : Capability()

    /** The provider can list the view [kind] ([CloudProvider.listView]); one entry per kind it has. */
    data class View(
        val kind: ViewKind,
    ) : Capability() {
        override fun toString(): String = "View($kind)"
    }

    override fun toString(): String = this::class.simpleName ?: "Capability"
}

/**
 * Result wrapper for optional [CloudProvider] operations.
 *
 * - [Success] carries the operation's value.
 * - [Unsupported] signals that the provider does not declare the given [Capability]
 *   and callers should take a different path (skip, degrade, warn). Never thrown —
 *   callers must handle both branches explicitly.
 */
sealed class CapabilityResult<out T> {
    data class Success<T>(
        val value: T,
    ) : CapabilityResult<T>()

    data class Unsupported(
        val capability: Capability,
        val reason: String,
    ) : CapabilityResult<Nothing>()

    /** True when this is [Success]. */
    val isSuccess: Boolean get() = this is Success

    /** True when this is [Unsupported]. */
    val isUnsupported: Boolean get() = this is Unsupported

    /** Return the [Success] value, or null if [Unsupported]. */
    fun valueOrNull(): T? = (this as? Success)?.value
}

/**
 * Thrown by adapter-internal helpers that prefer to fail fast on capability misuse, and by the handful of public
 * [CloudProvider] members whose refusal must be a typed error rather than a result value: the destructive operators
 * ([CloudProvider.deletePermanently], [CloudProvider.listTrash], [CloudProvider.emptyTrash],
 * [CloudProvider.purgeTrash]). Every other public member answers [CapabilityResult.Unsupported] instead.
 */
class UnsupportedCapabilityException(
    val capability: Capability,
    message: String,
) : RuntimeException(message)
