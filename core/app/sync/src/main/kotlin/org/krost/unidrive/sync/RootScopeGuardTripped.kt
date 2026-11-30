package org.krost.unidrive.sync

/**
 * gkrost/unidrive-cli#267: the sync_root-changed guard that tripped, as data. The state DB still indexes [storedRoot] while
 * the profile now points at [currentRoot]. A client keys on [TOKEN] and these paths; [message] is neutral English that names
 * no CLI flag. The CLI appends its own hint.
 */
data class SyncRootChangedTripped(
    val storedRoot: String,
    val currentRoot: String,
) {
    val message: String
        get() =
            "sync_root changed from '$storedRoot' to '$currentRoot'. " +
                "The state DB still indexes the old tree and would produce spurious del-remote actions."

    companion object {
        /** The stable token an IPC event carries for this guard. */
        const val TOKEN = "sync_root_changed_tripped"
    }
}

/** The abort for [SyncRootChangedTripped]. Still an [IllegalStateException]: callers that classify engine guards that way are unchanged. */
class SyncRootChangedTrippedException(
    val trip: SyncRootChangedTripped,
) : IllegalStateException(trip.message)

/**
 * gkrost/unidrive-cli#267: the scope-persistence guard that tripped, as data. The profile has a persisted effective scope
 * ([persistedScope]) and an un-scoped bidirectional apply would treat every cloud path outside it as a deletion candidate.
 * A client keys on [TOKEN] and the scope; [message] is neutral English that names no CLI flag.
 */
data class ScopeGuardTripped(
    val persistedScope: List<String>,
) {
    val message: String
        get() =
            "This profile has been used with scoped operations in the past. Persisted effective_scope: " +
                persistedScope.joinToString(", ") { "'$it'" } + ". " +
                "Running un-scoped bidirectional reconciliation would treat every cloud path outside the persisted scope " +
                "as a deletion candidate."

    companion object {
        /** The stable token an IPC event carries for this guard. */
        const val TOKEN = "scope_guard_tripped"
    }
}

/** The one-shot apply's abort for [ScopeGuardTripped]. Still an [IllegalStateException]. */
class ScopeGuardTrippedException(
    val trip: ScopeGuardTripped,
) : IllegalStateException(trip.message)
