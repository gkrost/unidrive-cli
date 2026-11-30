package org.krost.unidrive.engine

/**
 * gkrost/unidrive-cli#267: the remote-shrink guard that tripped, as data. A full enumeration observed [observedAlive] live
 * remote items against [baseline] previously-tracked ones, under [minPercent] percent. A client keys on [TOKEN] and these
 * numbers; [message] is neutral English that names no CLI flag. The CLI appends its own hint.
 */
data class RemoteShrinkTripped(
    val observedAlive: Int,
    val baseline: Int,
    val minPercent: Int,
) {
    val message: String
        get() =
            "Remote enumeration looks partial: a full scan observed only $observedAlive " +
                "live remote item(s) vs $baseline previously-tracked " +
                "(< $minPercent%). Refusing to reconcile to avoid " +
                "spurious mass uploads/deletes from an incomplete listing."

    companion object {
        /** The stable token an IPC event carries for this guard. */
        const val TOKEN = "remote_shrink_tripped"
    }
}

/** The one-shot apply's abort for [RemoteShrinkTripped]. Still an [IllegalStateException]: callers that classify engine guards that way are unchanged. */
class RemoteShrinkTrippedException(
    val trip: RemoteShrinkTripped,
) : IllegalStateException(trip.message)
