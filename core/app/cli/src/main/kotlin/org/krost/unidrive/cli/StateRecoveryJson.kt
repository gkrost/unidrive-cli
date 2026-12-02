package org.krost.unidrive.cli

import org.krost.unidrive.io.ndjsonString
import org.krost.unidrive.sync.StateDbRecovery

/**
 * The `state_recovery` object of `daemon.status` (gkrost/unidrive-cli#581): additive, present only after a corrupt
 * state.db was moved aside. In a file of its own, beside the runtime and StatusHealthJson (whose function count and
 * size ratchet baselines it would otherwise grow).
 */
internal fun stateRecoveryJson(r: StateDbRecovery): String =
    """{"reason":"corrupt","moved_to":${ndjsonString(r.movedTo.toString())},"at_ms":${r.atMs},"local_changes_lost":true,"message":${ndjsonString(r.message)}}"""
