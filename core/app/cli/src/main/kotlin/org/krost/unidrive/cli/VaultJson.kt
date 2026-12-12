package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.sync.VaultWriteOutcome
import java.nio.file.Files
import java.nio.file.Path
import javax.crypto.AEADBadTagException

/*
 * gkrost/unidrive-cli#973: `vault xtra-set --json` / `vault xtra-clear --json`, and `vault init|encrypt|decrypt|change-passphrase|forget|seal-credentials --json`. One JSON object on stdout, the
 * refusal carrying a stable `error` token (invalid_request, vault_absent, vault_bad_passphrase,
 * xtra_passphrase_mismatch, vault_exists, passphrase_too_short, reserved_entry, profile_configured, restore_failed), exit 0 or 1 as in human mode. Under --json nothing is ever prompted: the secrets come
 * only from the stdin flags, one line each (vault passphrase first), and a missing flag or line is invalid_request.
 */

/** The next line of standard input read byte by byte (nothing past the terminator is consumed), or null when it is empty. */
private fun stdinLineOrNull(): CharArray? {
    val bytes = java.io.ByteArrayOutputStream()
    while (true) {
        val b = System.`in`.read()
        if (b < 0 || b == '\n'.code) break
        bytes.write(b)
    }
    val line = bytes.toString(Charsets.UTF_8).removeSuffix("\r")
    return if (line.isEmpty()) null else line.toCharArray()
}

/** The passphrase change committed, but the stale sealing marker beside the vault could not be removed. */
internal const val STALE_MARKER_WARNING =
    "the new passphrase is in effect (the old one no longer opens the vault), but the stale sealing marker beside the vault could not be removed; it stays until the next vault read repairs it"

/** Sealing was switched in the vault and the credential files were rewritten, but the stale sealing marker could not be removed. */
internal const val SEAL_STALE_MARKER_WARNING =
    "the sealing setting is changed in the vault, but the stale sealing marker beside the vault could not be removed; " +
        "a locked start keeps treating sealing as on until the next vault read repairs it"

/** Any other vault write committed (the new contents are in the vault), but the stale sealing marker could not be removed. */
internal const val VAULT_STALE_MARKER_WARNING =
    "the vault holds the change, but the stale sealing marker beside the vault could not be removed; " +
        "a locked start keeps treating sealing as on until the next vault read repairs it"

// #1386: a write that committed but left the stale marker is a success with a warning, never a failure.
internal val VaultWriteOutcome.markerStale: Boolean get() = this is VaultWriteOutcome.CommittedMarkerStale

internal fun JsonObjectBuilder.staleMarkerWarning(stale: Boolean) {
    if (stale) putJsonArray("warnings") { add(JsonPrimitive(VAULT_STALE_MARKER_WARNING)) }
}

internal fun warnIfMarkerStale(stale: Boolean) {
    if (stale) System.err.println("Warning: $VAULT_STALE_MARKER_WARNING.")
}

private fun requireStdinSecret(flag: String): CharArray =
    stdinLineOrNull() ?: throw LifecycleError("invalid_request", "$flag was given but standard input held no passphrase")

private fun openVault(configDir: Path): Vault {
    val vault = Vault(configDir.resolve("vault.enc"))
    if (!vault.exists()) throw LifecycleError("vault_absent", "no vault found; run 'unidrive vault init' first")
    return vault
}

private fun <T> badPassphraseAsRefusal(block: () -> T): T =
    try {
        block()
    } catch (e: AEADBadTagException) {
        throw LifecycleError("vault_bad_passphrase", "wrong vault passphrase", e)
    }

internal fun xtraSetJson(
    configDir: Path,
    passphraseStdin: Boolean,
    xtraPassphraseStdin: Boolean,
): Int =
    reply(true) {
        val vault = openVault(configDir)
        if (!passphraseStdin || !xtraPassphraseStdin) {
            throw LifecycleError("invalid_request", "--json needs --passphrase-stdin and --xtra-passphrase-stdin; it never prompts")
        }
        val vaultPass = requireStdinSecret("--passphrase-stdin")
        val xtraPass = requireStdinSecret("--xtra-passphrase-stdin")
        try {
            val present = XtraAlgorithm.entries.filter { Files.exists(configDir.resolve(it.keyFileName)) }
            val opening = present.filter { xtraKeyFileOpens(it, configDir, xtraPass) }
            if (present.isNotEmpty() && opening.isEmpty()) {
                throw LifecycleError(
                    "xtra_passphrase_mismatch",
                    "the passphrase opens none of ${present.joinToString { it.keyFileName }}; nothing was stored",
                )
            }
            val outcome =
                badPassphraseAsRefusal {
                    ConfigFileTransaction.withLock(configDir.resolve("config.toml")) {
                        vault.writeReporting(vaultPass, setVaultXtraPassphrase(vault.read(vaultPass), String(xtraPass)))
                    }
                }
            buildJsonObject {
                put("ok", true)
                putJsonArray("key_files_not_under_passphrase") {
                    (present - opening.toSet()).forEach { add(JsonPrimitive(it.keyFileName)) }
                }
                staleMarkerWarning(outcome.markerStale)
            }
        } finally {
            vaultPass.fill('\u0000')
            xtraPass.fill('\u0000')
        }
    }

internal fun xtraClearJson(
    configDir: Path,
    passphraseStdin: Boolean,
): Int =
    reply(true) {
        val vault = openVault(configDir)
        if (!passphraseStdin) throw LifecycleError("invalid_request", "--json needs --passphrase-stdin; it never prompts")
        val passphrase = requireStdinSecret("--passphrase-stdin")
        try {
            var stale = false
            val removed =
                badPassphraseAsRefusal {
                    ConfigFileTransaction.withLock(configDir.resolve("config.toml")) {
                        forgetVaultEntry(vault, passphrase, XTRA_VAULT_ENTRY) { stale = true }
                    }
                }
            buildJsonObject {
                put("ok", true)
                put("removed", removed)
                staleMarkerWarning(stale)
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }

private fun requireFlags(
    vararg given: Boolean,
    message: String,
) {
    if (!given.all { it }) throw LifecycleError("invalid_request", message)
}

private fun requireLongEnough(passphrase: CharArray) {
    if (passphrase.size < Vault.MIN_PASSPHRASE_LENGTH) {
        throw LifecycleError("passphrase_too_short", "the passphrase must be at least ${Vault.MIN_PASSPHRASE_LENGTH} characters")
    }
}

internal fun vaultInitJson(
    configDir: Path,
    passphraseStdin: Boolean,
): Int =
    reply(true) {
        val vault = Vault(configDir.resolve("vault.enc"))
        if (vault.exists()) throw LifecycleError("vault_exists", "a vault already exists; use 'vault change-passphrase' to update it")
        requireFlags(passphraseStdin, message = "--json needs --passphrase-stdin; it never prompts")
        val passphrase = requireStdinSecret("--passphrase-stdin")
        try {
            requireLongEnough(passphrase)
            // init's write, reported (#1386): a marker left by a deleted vault may not be removable.
            val outcome = vault.writeReporting(passphrase, emptyMap())
            buildJsonObject {
                put("ok", true)
                staleMarkerWarning(outcome.markerStale)
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }

/** [moveCredentials] answers the number of profiles moved into the vault, or null without a config.toml. */
internal fun vaultEncryptJson(
    configDir: Path,
    passphraseStdin: Boolean,
    moveCredentials: (Vault, CharArray, onStaleMarker: () -> Unit) -> Int?,
): Int =
    reply(true) {
        val vault = openVault(configDir)
        requireFlags(passphraseStdin, message = "--json needs --passphrase-stdin; it never prompts")
        val passphrase = requireStdinSecret("--passphrase-stdin")
        try {
            var stale = false
            val moved = badPassphraseAsRefusal { moveCredentials(vault, passphrase) { stale = true } }
            buildJsonObject {
                put("ok", true)
                put("profiles", moved ?: 0)
                staleMarkerWarning(stale)
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }

/**
 * The presence proof of a vault re-key (gkrost/unidrive-cli#1325), asked where `[general] require_presence` asks for
 * one through the unlock helper's `sign` op: target `vault.change_passphrase` over no parameters — the verb has no
 * parameters, the vault of [configDir] is its only target, and the signed message carries [profile], whose anchor
 * the signature is verified against.
 */
internal fun requireVaultRekeyProof(
    configDir: Path,
    profile: () -> String,
    beforePrompt: () -> Unit = {},
) {
    CliPresence.proofFor(configDir, profile, "vault.change_passphrase", buildJsonObject { }, beforePrompt = beforePrompt)
}

internal fun vaultChangePassphraseJson(
    configDir: Path,
    profile: () -> String,
    passphraseStdin: Boolean,
    newPassphraseStdin: Boolean,
): Int =
    reply(true) {
        val vault = openVault(configDir)
        requireFlags(passphraseStdin, newPassphraseStdin, message = "--json needs --passphrase-stdin and --new-passphrase-stdin; it never reads a passphrase from the terminal (a required presence proof can still start an OS prompt)")
        vaultChangePassphraseJsonCore(vault, configDir, profile, { requireStdinSecret("--passphrase-stdin") }, { requireStdinSecret("--new-passphrase-stdin") })
    }

/**
 * The re-key of the `--json` form once the vault is open and the stdin flags are proven: both secrets are read
 * first (#1038), then the length floor, the presence proof and the locked write. The reads are lambdas so a test
 * can hand in arrays it keeps references to; both passphrases are zeroed once the write answered — on the success
 * path and on every failure path (#1322).
 */
internal fun vaultChangePassphraseJsonCore(
    vault: Vault,
    configDir: Path,
    profile: () -> String,
    readOld: () -> CharArray,
    readNew: () -> CharArray,
): JsonObject {
    val oldPass = readOld()
    var newPass: CharArray? = null
    try {
        // #1038: both secrets first, then read and write under the config lock, so no other vault writer's entry is lost.
        // fresh is a val the lock's lambda can capture; newPass is the same array, kept for the finally to zero.
        val fresh = readNew()
        newPass = fresh
        requireLongEnough(fresh)
        // #1325: the current passphrase is checked before the presence prompt, as the console mode checks it before its
        // prompts; with presence off there is no prompt, so no extra read: the locked read below is the only one.
        badPassphraseAsRefusal { requireVaultRekeyProof(configDir, profile) { vault.read(oldPass) } }
        val outcome =
            badPassphraseAsRefusal {
                ConfigFileTransaction.withLock(configDir.resolve("config.toml")) {
                    vault.writeReporting(fresh, vault.read(oldPass))
                }
            }
        return buildJsonObject {
            put("ok", true)
            // Committed with a warning: the new passphrase already opens the vault (and the old one no longer does).
            if (outcome is VaultWriteOutcome.CommittedMarkerStale) {
                putJsonArray("warnings") { add(JsonPrimitive(STALE_MARKER_WARNING)) }
            }
        }
    } finally {
        oldPass.fill('\u0000')
        newPass?.fill('\u0000')
    }
}

internal fun vaultDecryptJson(
    configDir: Path,
    passphraseStdin: Boolean,
): Int =
    reply(true) {
        val vault = openVault(configDir)
        requireFlags(passphraseStdin, message = "--json needs --passphrase-stdin; it never prompts")
        val passphrase = requireStdinSecret("--passphrase-stdin")
        try {
            val report =
                try {
                    badPassphraseAsRefusal { decryptVaultReport(configDir, passphrase) { } }
                } catch (e: IllegalArgumentException) {
                    // restoreVaultCredentials refuses before it writes: the vault is kept.
                    throw LifecycleError("restore_failed", "the credentials could not be restored; the vault was kept", e)
                }
            buildJsonObject {
                put("ok", true)
                put("restored_profiles", report.restoredProfiles)
                putJsonArray("orphans") { report.orphans.forEach { add(JsonPrimitive(it)) } }
                put("vault_deleted", !vault.exists())
                staleMarkerWarning(report.staleMarker)
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }

internal fun vaultForgetJson(
    configDir: Path,
    profile: String,
    passphraseStdin: Boolean,
): Int =
    reply(true) {
        val vault = openVault(configDir)
        if (isReservedVaultSection(profile)) {
            throw LifecycleError("reserved_entry", "'$profile' is a reserved vault entry, not a profile; nothing was dropped")
        }
        requireFlags(passphraseStdin, message = "--json needs --passphrase-stdin; it never prompts")
        val passphrase = requireStdinSecret("--passphrase-stdin")
        try {
            val configPath = configDir.resolve("config.toml")
            var stale = false
            val removed =
                badPassphraseAsRefusal {
                    ConfigFileTransaction.withLock(configPath) {
                        // The entry of a configured profile is the only copy of its credentials: never dropped here.
                        if (Files.exists(configPath) &&
                            profile in SyncConfig.parseRaw(Files.readString(configPath), configPath.toString()).providers
                        ) {
                            throw LifecycleError("profile_configured", "profile '$profile' is still configured; remove it with 'unidrive profile remove $profile'")
                        }
                        forgetVaultEntry(vault, passphrase, profile) { stale = true }
                    }
                }
            buildJsonObject {
                put("ok", true)
                put("profile", profile)
                put("removed", removed)
                staleMarkerWarning(stale)
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }

internal fun vaultSealCredentialsJson(
    configDir: Path,
    state: String,
    passphraseStdin: Boolean,
): Int {
    val enabled =
        when (state) {
            "on" -> true
            "off" -> false
            else -> {
                // The human mode's usage error: exit code 2.
                emitJson(lifecycleErrorJson(LifecycleError("invalid_request", "expected on or off, got '$state'")))
                return 2
            }
        }
    return reply(true) {
        val vault = openVault(configDir)
        requireFlags(passphraseStdin, message = "--json needs --passphrase-stdin; it never prompts")
        val passphrase = requireStdinSecret("--passphrase-stdin")
        try {
            // writeReporting: a committed write whose stale marker could not be removed is reported, not thrown
            // (#1386, as #1362 does for change-passphrase); the credential files are rewritten either way.
            val (written, outcome) =
                badPassphraseAsRefusal {
                    ConfigFileTransaction.withLock(configDir.resolve("config.toml")) {
                        withCredentialSeal(vault.read(passphrase), enabled).let { it to vault.writeReporting(passphrase, it) }
                    }
                }
            val (profiles, configSecrets) = migrateUnderVaultPolicy(configDir, written).toJson()
            buildJsonObject {
                put("ok", true)
                put("sealing", if (enabled) "on" else "off")
                put("profiles", profiles)
                put("config_secrets", configSecrets)
                if (outcome is VaultWriteOutcome.CommittedMarkerStale) {
                    putJsonArray("warnings") { add(JsonPrimitive(SEAL_STALE_MARKER_WARNING)) }
                }
            }
        } finally {
            passphrase.fill('\u0000')
        }
    }
}
