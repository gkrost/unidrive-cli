package org.krost.unidrive.cli

import org.krost.unidrive.engine.RemoteShrinkTripped
import org.krost.unidrive.engine.RemoteShrinkTrippedException
import org.krost.unidrive.sync.EmptySyncRootTripped
import org.krost.unidrive.sync.EmptySyncRootTrippedException

/**
 * gkrost/unidrive-cli#267: what the CLI tells the operator for the remote-shrink and empty-sync_root guards. The engine's
 * outcome carries neutral text; the hints that name CLI flags live here, so the wording on the terminal is what it was
 * before the outcomes became typed (pinned by GuardCliTextTest).
 */
internal object GuardCliText {
    private const val SHRINK_HINT =
        " Do NOT use --force-delete (it would apply the bad plan). Re-run when the connection is " +
            "healthy; if you really removed most remote files, rebuild with --reset."
    private const val EMPTY_ROOT_HINT =
        " To rehydrate from cloud, re-run with --download-only. To proceed with a bidirectional sync after " +
            "an intentional local wipe, re-run with --force-delete."

    fun message(trip: RemoteShrinkTripped): String = trip.message + SHRINK_HINT

    fun message(trip: EmptySyncRootTripped): String = trip.message + EMPTY_ROOT_HINT

    /** The CLI's message for an engine guard exception, or null when [failure] is not one of the typed guards. */
    fun messageOrNull(failure: Throwable): String? =
        when (failure) {
            is RemoteShrinkTrippedException -> message(failure.trip)
            is EmptySyncRootTrippedException -> message(failure.trip)
            else -> null
        }

    /** The `sync --watch` boot-pass stderr line; a typed guard keeps its CLI recovery hint. */
    fun watchBootFailureLine(failure: Throwable): String = "Boot sync failed: ${messageOrNull(failure) ?: failure.message}"

    /** The `sync --watch` retry stderr line; a typed guard keeps its CLI recovery hint. */
    fun watchCycleFailureLine(
        attempt: Int,
        backoffMs: Long,
        failure: Throwable,
    ): String = "Sync cycle failed (attempt $attempt), retrying in ${backoffMs / 1000}s: ${messageOrNull(failure) ?: failure.message}"
}
