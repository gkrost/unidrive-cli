package org.krost.unidrive.hydration

import org.krost.unidrive.sync.acknowledgeParentGone
import org.krost.unidrive.sync.forgetParentGoneAcknowledgement
import org.krost.unidrive.sync.parentGoneRefusalCounts
import org.krost.unidrive.sync.refusedParentGone

/** What a client may ask of a cloud folder that is gone (gkrost/unidrive-cli#1104, owner decision 2026-11-30: ask the user). */
enum class ParentGoneAction(val wire: String) {
    /** Upload the files again: make the cloud folder (and its parents) and offer each refused row once. */
    RECREATE("recreate"),

    /** Keep them only on this computer: the folder leaves `uploads.parent_gone`; the rows stay refused and the files stay. */
    KEEP_LOCAL("keep_local"),
    ;

    companion object {
        fun fromWire(wire: String?): ParentGoneAction? = entries.firstOrNull { it.wire == wire }
    }
}

/** The answer to a `uploads.parent_gone.resolve`. */
sealed class ParentGoneResolution {
    /** [rows] refused rows were offered once. */
    data class Offered(val rows: Int) : ParentGoneResolution()

    /** [rows] refused rows are no longer reported; the folder is acknowledged. */
    data class Acknowledged(val rows: Int) : ParentGoneResolution()

    /** The folder is not a path the engine could have refused (empty, not absolute, the root). */
    data object FolderUnknown : ParentGoneResolution()

    /** No alive row holds a refusal for this folder now (it was resolved already, or never refused). */
    data object NotParentGone : ParentGoneResolution()

    /** The cloud folder could not be made; [reason] is the engine's or provider's redacted words. */
    data class CreateFailed(val reason: String) : ParentGoneResolution()
}

/**
 * `uploads.parent_gone.resolve` (gkrost/unidrive-cli#1104). Removing the local copies is the client's, through its mass-delete
 * guard; the engine has no verb for it.
 */
internal class ParentGoneResolver(
    private val impl: HydrationImpl,
) {
    suspend fun resolve(
        folder: String,
        action: ParentGoneAction,
    ): ParentGoneResolution {
        if (!folder.startsWith("/") || folder.trimEnd('/').isEmpty()) return ParentGoneResolution.FolderUnknown
        // What `daemon.status` reports: the rows whose refusal still holds for their bytes.
        val rows = impl.stateDb.parentGoneRefusalCounts()[folder] ?: 0
        if (rows == 0) return ParentGoneResolution.NotParentGone
        return when (action) {
            ParentGoneAction.KEEP_LOCAL -> {
                impl.stateDb.acknowledgeParentGone(folder)
                ParentGoneResolution.Acknowledged(rows)
            }
            ParentGoneAction.RECREATE -> recreate(folder)
        }
    }

    private suspend fun recreate(folder: String): ParentGoneResolution {
        when (val made = impl.mkdirParents(folder)) {
            MkdirResult.Ok, MkdirResult.Existed -> Unit
            MkdirResult.ParentNotFound -> return ParentGoneResolution.CreateFailed("parent_not_found")
            is MkdirResult.Failed -> return ParentGoneResolution.CreateFailed(made.error.message)
        }
        impl.stateDb.forgetParentGoneAcknowledgement(folder)
        // The folder exists in the cloud again: clear and offer every row refused for it (and for the folders above, which now exist too).
        val levels = folder.split('/').filter { it.isNotEmpty() }
        val rows = impl.stateDb.refusedParentGone((1..levels.size).map { "/" + levels.take(it).joinToString("/") })
        return ParentGoneResolution.Offered(impl.parentBackOffers.offerRows(rows))
    }
}
