package org.krost.unidrive.cli

import org.krost.unidrive.io.ndjsonString
import org.krost.unidrive.sync.ProfileMode

/**
 * The shapes and the capability of the vault verbs and the locked daemon.status (issue#796),
 * beside the health objects they extend (StatusHealthJson.kt).
 */

/**
 * gkrost/unidrive-cli#1329: what a client says when the profile's daemon is locked (it answered `vault_locked`, or its
 * `daemon.status` carries `locked: true`). The CLI has no unlock command of its own: the way in is the daemon's
 * `vault.unlock` verb (a front-end), or a restart where the daemon can ask for the passphrase.
 */
internal fun lockedDaemonMessage(profile: String): String =
    "the daemon of profile '$profile' is locked: its vault is not unlocked. Unlock it over vault.unlock (your front-end), " +
        "or restart it where it can ask for the passphrase: `unidrive -p $profile daemon stop`, then `unidrive -p $profile daemon run` in a terminal"

/**
 * The `capabilities` array of the locked daemon.status shape (issue#796): the mode's own
 * capabilities and the vault verbs — the provider-dependent set is not known before the tail runs.
 */
internal fun lockedCapabilitiesJson(profileMode: ProfileMode): String =
    (profileMode.capabilities + VAULT_UNLOCK_CAPABILITY + VAULT_LOCKED_CAPABILITY).joinToString(",", "[", "]") { ndjsonString(it) }

/**
 * The `daemon.status` shape of a daemon that started locked (issue#796): the handshake, mode and
 * capability members the unlocked reply carries, `locked: true`, and nothing that needs the
 * provider — it is not built until vault.unlock. The unlocked tail replaces this shape (the handler
 * delegates).
 */
internal fun lockedDaemonStatusJson(
    modeJson: String,
    capabilitiesJson: String,
    presenceJson: String,
    uptimeMs: Long,
    clientsConnected: Int,
    ipcJson: String,
): String =
    JsonMembers()
        .put("ok", "true")
        .put("protocol_version", DaemonRuntime.IPC_PROTOCOL_VERSION.toString())
        .put("contract_level", DaemonRuntime.IPC_CONTRACT_LEVEL.toString())
        .put("engine_version", ndjsonString(BuildInfo.versionString()))
        .put("engine_build_time_ms", BuildInfoReport.buildTimeMs()?.toString() ?: "null")
        .put("mode", modeJson)
        .put("capabilities", capabilitiesJson)
        .put("presence", presenceJson)
        .put("uptime_ms", uptimeMs.toString())
        .put("clients_connected", clientsConnected.toString())
        .put("locked", "true")
        .put("ipc", ipcJson)
        .render()
