package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.sync.StateDbRecovery

/**
 * The `state_recovery` object of `daemon.status` (gkrost/unidrive-cli#581): additive, present only after a corrupt
 * state.db was moved aside. In a file of its own, beside the runtime and StatusHealthJson (whose function count and
 * size ratchet baselines it would otherwise grow).
 */
internal fun stateRecoveryJson(r: StateDbRecovery): JsonObject =
    buildJsonObject {
        put("reason", "corrupt")
        put("moved_to", r.movedTo.toString())
        put("at_ms", r.atMs)
        put("local_changes_lost", true)
        put("message", r.message)
    }
