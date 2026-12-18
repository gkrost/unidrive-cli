package org.krost.unidrive.cli

import org.krost.unidrive.FrozenNames
import org.krost.unidrive.ProviderRegistry
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.sync.ConfigSecrets
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.io.VAULT_PASSPHRASE_ENV
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

private val vaultStartLog = LoggerFactory.getLogger("org.krost.unidrive.cli.DaemonVaultStart")

/**
 * The daemon-start vault resolution and the vault seam behind the `vault.unlock` / `vault.lock`
 * verbs (issue#796), as extensions of [Main] so the command layer keeps calling them on the
 * instance: the chain runs once per start ([Main.resolveDaemonVaultStart]), a locked daemon's
 * re-resolution throws [VaultLockedException] instead of exiting, and [Main.daemonVault] carries
 * the gate the lifecycle serves. The passphrase-chain members live in PassphraseChain.kt; the
 * vault data and the locked flag stay on [Main] (`vaultDataCache`, `daemonVaultLocked`) because the
 * CLI commands read them through [Main.loadVaultData] and [Main.mergeVaultCreds].
 */

/** The vault passphrase through the chain (env → systemd credential → unlock helper → console, issue#796). */
internal fun Main.vaultPassphraseResolution(): PassphraseResolution =
    resolvePassphrase(
        secretKind = "vault",
        envName = VAULT_PASSPHRASE_ENV,
        credentialName = FrozenNames.SYSTEMD_CREDENTIAL_VAULT_PASS,
        configDir = baseConfigDir,
        helperConfig = rawGeneral().unlock_helper,
        prompt = "Vault passphrase: ",
        sources = effectivePassphraseSources(),
    )

/**
 * One vault resolution for a daemon start (issue#796, decision D6): the chain runs here, once,
 * before the credential health reads the vault. A headless run with `vault.enc` and no
 * answering source starts locked when the profile reads vaulted fields — or exits 78 when
 * `[general] require_vault` keeps the systemd semantics — and runs normally when the profile
 * needs no vaulted fields at all.
 */
internal fun Main.resolveDaemonVaultStart(
    profile: ProfileInfo,
    general: org.krost.unidrive.sync.RawGeneral,
): DaemonVaultStart {
    val vault = Vault(baseConfigDir.resolve("vault.enc"))
    if (!vault.exists()) {
        return DaemonVaultStart.Ready(emptyMap<String, Map<String, String>>().also { vaultDataCache = it })
    }
    return when (val resolution = vaultPassphraseResolutionFor(general, vault.sealingMarked, profile)) {
        is PassphraseResolution.Secret ->
            DaemonVaultStart.Ready(readVaultForDaemon(vault, resolution.chars))
        is PassphraseResolution.Refused ->
            if (resolution.consoleWasPresent) {
                System.err.println("Error: could not read passphrase.")
                kotlin.system.exitProcess(1)
            } else if (general.require_vault == true) {
                // The operator keeps the shipped systemd semantics: a start without a
                // passphrase is a clean-stop refusal (exit 78), not a locked daemon.
                System.err.println("Error: vault.enc exists but no passphrase is available (${resolution.detail}).")
                System.err.println("[general] require_vault is set: refusing to run locked (exit 78).")
                kotlin.system.exitProcess(MODE_REFUSAL_EXIT)
            } else if (!vault.sealingMarked && !profileNeedsVaultedFields(profile)) {
                // Nothing of this profile comes out of the vault: it runs normally while the
                // vault itself waits for its unlock (the fields of other profiles stay sealed).
                DaemonVaultStart.Ready(emptyMap<String, Map<String, String>>().also { vaultDataCache = it })
            } else {
                daemonVaultLocked = true
                CredentialSeal.publish(key = null, keyRequired = vault.sealingMarked)
                DaemonVaultStart.Locked(resolution.detail)
            }
    }
}

// vaultPassphraseResolution with the start's own [general]; the sources come from passphraseSourcesFactory, which a
// test replaces to show that a headless start never reads a console. The start has a profile in hand, so the unlock
// request names it and its origin (#1544); the name goes on the wire only when it is a valid profile name.
private fun Main.vaultPassphraseResolutionFor(
    general: org.krost.unidrive.sync.RawGeneral,
    sealingMarked: Boolean,
    profile: ProfileInfo,
): PassphraseResolution =
    resolvePassphrase(
        secretKind = "vault",
        envName = VAULT_PASSPHRASE_ENV,
        credentialName = FrozenNames.SYSTEMD_CREDENTIAL_VAULT_PASS,
        configDir = baseConfigDir,
        helperConfig = general.unlock_helper,
        prompt = "Vault passphrase: ",
        profile = profile.name,
        origin = UnlockHelper.ORIGIN_DAEMON_START,
        sources = if (sealingMarked) passphraseSourcesFactory().withoutConsole() else passphraseSourcesFactory(),
    )

// A marked start never waits on a prompt: it takes the locked start and waits for vault.unlock.
private fun PassphraseSources.withoutConsole() =
    PassphraseSources(env = env, consolePresent = { false }, consoleRead = { null }, helper = helper, vaultSecret = vaultSecret, readCredential = readCredential)

/** The vault read of a daemon start: the same verdicts as [loadVaultData]'s, with the data returned instead of cached. */
private fun Main.readVaultForDaemon(
    vault: Vault,
    passphrase: CharArray,
): Map<String, Map<String, String>> =
    try {
        vault.readTruncatedAsFailed(passphrase).also {
            installCredentialSeal(it)
            vaultDataCache = it
        }
    } catch (_: javax.crypto.AEADBadTagException) {
        System.err.println("Error: Wrong vault passphrase.")
        kotlin.system.exitProcess(1)
    } catch (e: java.security.GeneralSecurityException) {
        System.err.println("Error: Vault decryption failed: ${e.message}")
        kotlin.system.exitProcess(1)
    }

/**
 * #1046 item 4: [Vault.read], with the IllegalStateException of a truncated vault.enc turned into a failed decryption
 * that each caller's GeneralSecurityException branch answers. An IllegalStateException thrown after the read (the
 * seal install, a rewrite's change) is not caught as one.
 */
internal fun Vault.readTruncatedAsFailed(passphrase: CharArray): Map<String, Map<String, String>> =
    try {
        read(passphrase)
    } catch (e: IllegalStateException) {
        throw java.security.GeneralSecurityException(e.message, e)
    }

/**
 * The `vault.unlock` attempt behind the IPC verb (issue#796): the passphrase is checked against
 * the vault file; on success the data is cached and the daemon's locked state ends.
 */
internal fun Main.daemonUnlockVault(passphrase: CharArray): VaultUnlockOutcome {
    val vault = Vault(baseConfigDir.resolve("vault.enc"))
    return try {
        VaultUnlockOutcome.Ok(vault.readTruncatedAsFailed(passphrase).also { data ->
            installCredentialSeal(data)
            vaultDataCache = data
            daemonVaultLocked = false
            // #859: with the seal key now in memory, config.toml's secret fields are (re)sealed, or rewritten
            // platform-only after `seal-credentials off`, as a start with the vault already open does.
            ConfigSecretMigration.migrateAtStart(baseConfigDir.resolve("config.toml"))
        })
    } catch (_: javax.crypto.AEADBadTagException) {
        VaultUnlockOutcome.BadPassphrase
    } catch (e: java.security.GeneralSecurityException) {
        VaultUnlockOutcome.Failed(e.message ?: "vault read failed")
    }
}

/**
 * The `vault.lock` side (issue#796): the data — and the credential seal key (#797) — is gone from memory until the
 * next unlock. The key and the locked policy leave in one transition (issue#1326): a writer already running against
 * this process must never see the no-key, no-requirement state in between and write an entry platform-only.
 */
internal fun Main.dropVaultData() {
    vaultDataCache = null
    CredentialSeal.publish(key = null, keyRequired = Vault(baseConfigDir.resolve("vault.enc")).sealingMarked)
    daemonVaultLocked = true
}

/**
 * The vault seam a daemon runs with (issue#796): non-null when `vault.enc` exists — the verbs
 * are registered and the `vault-unlock:v1` capability advertised — with the gate starting
 * locked exactly on a [DaemonVaultStart.Locked] start.
 */
internal fun Main.daemonVault(
    start: DaemonVaultStart,
    internxtProfile: String? = null,
): DaemonVault? {
    if (!Files.exists(baseConfigDir.resolve("vault.enc"))) return null
    val gate =
        when (start) {
            is DaemonVaultStart.Ready -> VaultGate.unlocked()
            is DaemonVaultStart.Locked -> VaultGate.lockedStart(start.reason)
        }
    return DaemonVault(
        gate,
        unlockAttempt = ::daemonUnlockVault,
        dropData = ::dropVaultData,
        passphraseMatches = ::vaultPassphraseMatches,
        internxtProfile = internxtProfile,
        rewrite = ::rewriteDaemonVault,
    )
}

/**
 * gkrost/unidrive-cli#861: one rewrite of vault.enc by the running daemon. [passphrase] opens it, [change] applies to
 * what it holds, the result is written under the config lock every vault writer takes, and it becomes the in-memory
 * vault data (the passphrase itself is not kept). A wrong passphrase writes nothing.
 */
internal fun Main.rewriteDaemonVault(
    passphrase: CharArray,
    change: (Map<String, Map<String, String>>) -> Map<String, Map<String, String>>,
): VaultUnlockOutcome {
    val vault = Vault(baseConfigDir.resolve("vault.enc"))
    return try {
        ConfigFileTransaction.withLock(baseConfigDir.resolve("config.toml")) {
            val data = change(vault.readTruncatedAsFailed(passphrase))
            // #1386: the new vault is installed even when its stale sealing marker stays; the rewrite answers ok, and
            // says so in the outcome so the verb's reply carries the warning (#1494).
            val stale = vault.writeReporting(passphrase, data).markerStale
            if (stale) {
                vaultStartLog.warn("Vault rewritten, but the stale sealing marker beside it could not be removed; the next vault read repairs it")
            }
            vaultDataCache = data
            VaultUnlockOutcome.Ok(data, staleMarker = stale)
        }
    } catch (_: javax.crypto.AEADBadTagException) {
        VaultUnlockOutcome.BadPassphrase
    } catch (e: java.security.GeneralSecurityException) {
        VaultUnlockOutcome.Failed(e.javaClass.simpleName)
    } catch (e: java.io.IOException) {
        VaultUnlockOutcome.Failed(e.javaClass.simpleName)
    }
}

/** gkrost/unidrive-cli#798: whether [passphrase] opens vault.enc; the data read is dropped at once. */
internal fun Main.vaultPassphraseMatches(passphrase: CharArray): Boolean =
    try {
        Vault(baseConfigDir.resolve("vault.enc")).readTruncatedAsFailed(passphrase)
        true
    } catch (_: java.security.GeneralSecurityException) {
        false
    }

/**
 * Whether [profile]'s provider type has required vault fields that neither config.toml nor the
 * environment provides — the fields only the vault can supply once it is unlocked (issue#796).
 * The daemon of a profile that needs nothing from the vault runs normally while locked.
 *
 * The vault's field set is [Vault.SENSITIVE_FIELDS], not the prompt's presentation: an unmasked
 * required prompt (S3's `access_key_id`) is still a field the vault stores and can supply
 * (issue#796 review). The environment mappings are read in their declared direction — env var →
 * config field — so a credential the provider takes from the environment counts as available.
 * A profile whose credentials.json is sealed under the vault key (#797) needs the vault too: it stays locked until
 * vault.unlock brings the seal key.
 */
internal fun Main.profileNeedsVaultedFields(profile: ProfileInfo): Boolean {
    if (profileNeedsVaultedXtraPassphrase(profile)) return true
    val factory = ProviderRegistry.get(profile.type) ?: return false
    if (factory.needsCredentialSeal(baseConfigDir.resolve(profile.name))) return true
    // #859: a provider secret field of config.toml sealed under the vault key opens only after vault.unlock.
    if (profile.rawProvider.hasSealedSecretField()) return true
    val vaultFields = factory.credentialPrompts().filter { it.required && it.key in Vault.SENSITIVE_FIELDS }
    if (vaultFields.isEmpty()) return false
    val rp =
        runCatching {
            ConfigSecrets.decode(profile.rawProvider, profile.name, baseConfigDir.resolve("config.toml"))
        }.getOrNull()
    return vaultFields.any { prompt ->
        val inConfig = rawProviderSecret(rp, prompt.key)?.takeIf { it.isNotBlank() } != null
        val inEnv = factory.envVarMappings().any { (envVar, field) ->
            field == prompt.key && !LifecycleHooks.env(envVar).isNullOrBlank()
        }
        !inConfig && !inEnv
    }
}

/** The `[general]` section of config.toml, read tolerantly: a missing or broken file is the defaults. */
internal fun Main.rawGeneral(): org.krost.unidrive.sync.RawGeneral {
    val configFile = baseConfigDir.resolve("config.toml")
    if (!Files.exists(configFile)) return org.krost.unidrive.sync.RawGeneral()
    return runCatching {
        SyncConfig.parseRaw(Files.readString(configFile), configFile.toString()).general
    }.getOrDefault(org.krost.unidrive.sync.RawGeneral())
}

/**
 * Whether [profile] sets `xtra_encryption` and neither the environment nor a systemd credential supplies its
 * passphrase, and the vault is known to carry the `.xtra` entry: then the vault is the way in, so a vault that waits
 * for its unlock keeps the profile's daemon waiting too (issue#796). Whether the vault holds `.xtra` is readable only
 * after an unlock, so it is known from the marker beside `vault.enc` ([Vault.carriesXtra]), kept by every vault
 * write and read. Without the marker (a helper-only install, a vault never unlocked since the entry was set) the
 * profile starts unlocked and the helper answers at the first content operation, as before.
 */
private fun Main.profileNeedsVaultedXtraPassphrase(profile: ProfileInfo): Boolean {
    if (profile.rawProvider?.xtra_encryption != true) return false
    if (!Vault(baseConfigDir.resolve("vault.enc")).carriesXtra) return false
    if (!LifecycleHooks.env(org.krost.unidrive.io.XTRA_PASSPHRASE_ENV).isNullOrBlank()) return false
    val credentials = LifecycleHooks.env("CREDENTIALS_DIRECTORY")
    return credentials.isNullOrBlank() || !Files.isRegularFile(Path.of(credentials).resolve(FrozenNames.SYSTEMD_CREDENTIAL_XTRA_PASS))
}

internal fun org.krost.unidrive.sync.RawProvider?.hasSealedSecretField(): Boolean =
    this != null &&
        listOf(access_key_id, secret_access_key, password, client_id, client_secret)
            .any { it?.startsWith(org.krost.unidrive.auth.KeyedCredentialProtector.PREFIX) == true }
