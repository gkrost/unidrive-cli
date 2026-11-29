package org.krost.unidrive.sync

/**
 * gkrost/unidrive-cli#267: the empty-sync_root guard that tripped, as data. The local [syncRoot] is empty while the state DB
 * knows [hydrated] previously-hydrated entries (of [total]). A client keys on [TOKEN] and these numbers; [message] is neutral
 * English that names no CLI flag. The CLI appends its own hint.
 */
data class EmptySyncRootTripped(
    val syncRoot: String,
    val hydrated: Int,
    val total: Int,
) {
    val message: String
        get() =
            "Local sync_root '$syncRoot' is empty, but state DB knows " +
                "$hydrated previously-hydrated entries (of $total total). " +
                "sync_root probably points at the wrong directory."

    companion object {
        /** The stable token an IPC event carries for this guard. */
        const val TOKEN = "empty_sync_root_tripped"
    }
}

/** The one-shot apply's abort for [EmptySyncRootTripped]. Still an [IllegalStateException]: callers that classify engine guards that way are unchanged. */
class EmptySyncRootTrippedException(
    val trip: EmptySyncRootTripped,
) : IllegalStateException(trip.message)
