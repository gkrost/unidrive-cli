package org.krost.unidrive.cli

import org.krost.unidrive.CloudProvider
import org.krost.unidrive.FrozenNames
import org.krost.unidrive.io.XTRA_PASSPHRASE_ENV
import org.krost.unidrive.io.VAULT_PASSPHRASE_ENV
import org.krost.unidrive.sync.RawProvider
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.xtra.AgeV1Strategy
import org.krost.unidrive.xtra.AesGcmStrategy
import org.krost.unidrive.xtra.TinkStreamingStrategy
import org.krost.unidrive.xtra.XtraAgeKeyStore
import org.krost.unidrive.xtra.XtraEncryptedProvider
import org.krost.unidrive.xtra.XtraPlaintextListings
import org.krost.unidrive.xtra.XtraKeyManager
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import org.krost.unidrive.xtra.XtraTinkKeyStore
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * The X-tra layer (client-side encryption, config key `xtra_encryption`): every provider this CLI builds is
 * wrapped when the profile opts in, so every command that moves content — sync, daemon, get, verify, relocate —
 * sees plaintext while the provider stores ciphertext. The strategy owns its key material and loads it lazily on
 * the first content operation ([XtraEncryptedProvider]); commands that only list, authenticate or report never
 * need the passphrase. The algorithm's key file lives beside config.toml (the token path's parent), one per
 * installation — and an aes-gcm-sym, age-v1 or tink-aes-gcm profile has only its own key store, never an RSA pair.
 */
internal fun Main.wrapWithXtra(
    rp: RawProvider?,
    provider: CloudProvider,
    tokenPath: Path,
): CloudProvider {
    if (rp == null || rp.xtra_encryption != true) {
        refuseIfXtraEncryptionDropped(tokenPath.fileName.toString(), rp, tokenPath)
        return provider
    }
    // Name encryption (#1007) is gated before anything else of an encrypted profile: an engine without it refuses to run.
    refuseIfXtraNamesBlocked(tokenPath.fileName.toString(), rp, tokenPath)
    val name = ProfileSettings.effectiveXtraAlgorithm(rp)
    val algorithm = XtraAlgorithm.named(name) ?: run {
        val known = XtraAlgorithm.entries.joinToString(", ") { it.configName }
        val line = "unknown xtra_algorithm \"$name\" (known: $known)."
        refuse("configuration_error", line, listOf("Error: $line"))
    }
    // The key file comes from the same table `profile set` guards with. It never self-generates on the first
    // content operation (a root secret must not appear silently); it must exist, or the profile refuses to run.
    val keyPath = tokenPath.parent.resolve(algorithm.keyFileName)
    if (!Files.exists(keyPath)) {
        val line = "a profile sets xtra_encryption with xtra_algorithm = \"$name\" but $keyPath does not exist."
        refuse(
            "xtra_key_missing",
            "$line Create it first: ${algorithm.initCommand}",
            listOf("Error: $line", "Create it first: ${algorithm.initCommand}"),
        )
    }
    try {
        XtraEncryptionMarker.set(tokenPath)
    } catch (e: IOException) {
        val line = "the X-tra marker ${tokenPath.resolve(XtraEncryptionMarker.FILE_NAME)} could not be written (${e.javaClass.simpleName}); " +
            "refusing to start, so a later config.toml without xtra_encryption is still caught."
        refuse("xtra_marker_write_failed", line, listOf("Error: $line"))
    }
    // #1322: each strategy's key load is the passphrase's last use, so it is zeroed once the load answered (the two
    // AES ones here, age-v1 and tink-aes-gcm inside their strategy).
    val strategy =
        when (algorithm) {
            XtraAlgorithm.AES_GCM_SYM -> AesGcmStrategy.symmetric(lazy { XtraSymmetricKeyStore(keyPath).also { store -> withXtraPassphrase(use = store::load) } })
            XtraAlgorithm.AES_GCM -> AesGcmStrategy(lazy { XtraKeyManager(keyPath).also { keys -> withXtraPassphrase(use = keys::load) } })
            XtraAlgorithm.AGE_V1 -> AgeV1Strategy(lazy { XtraAgeKeyStore(keyPath) }, this::xtraPassphrase)
            XtraAlgorithm.TINK_AES_GCM -> TinkStreamingStrategy(lazy { XtraTinkKeyStore(keyPath) }, this::xtraPassphrase)
        }
    // The listings decorator sits below the cipher, so both halves see the same provider: the listings answer
    // the plaintext size the engines' size contracts hold downloads against, and the cipher seals the content
    // and answers the hash questions with "cannot tell" (the AEAD tag is the integrity check).
    return XtraEncryptedProvider(XtraPlaintextListings(provider, strategy), strategy)
}

/**
 * Why the X-tra passphrase is needed, the first clause of the no-source refusal (issue#1363): a profile
 * with X-tra on is being opened. Every caller that resolves it before any profile exists names its own
 * reason ([XTRA_PASSPHRASE_IMPORT_REASON], [XTRA_PASSPHRASE_INIT_REASON], [XTRA_PASSPHRASE_INIT_AGE_REASON],
 * [XTRA_PASSPHRASE_EXPORT_AGE_REASON], [XTRA_PASSPHRASE_IMPORT_AGE_REASON], [XTRA_PASSPHRASE_INIT_TINK_REASON]).
 */
internal const val XTRA_PASSPHRASE_PROFILE_REASON = "xtra_encryption is on"

/** `xtra import-key`: the import checks the key with the passphrase. */
internal const val XTRA_PASSPHRASE_IMPORT_REASON = "importing an X-tra key needs its passphrase to check it"

/** `xtra init` (aes-gcm-sym): the fresh key is sealed under the installation's passphrase. */
internal const val XTRA_PASSPHRASE_INIT_REASON = "generating an X-tra key needs a passphrase to seal it"

/** `xtra init-age`: the fresh identity is sealed under the installation's passphrase. */
internal const val XTRA_PASSPHRASE_INIT_AGE_REASON = "generating an age identity needs a passphrase to seal it"

/** `xtra export-age`: the identity file opens only under the installation's passphrase. */
internal const val XTRA_PASSPHRASE_EXPORT_AGE_REASON =
    "exporting an age identity needs the installation's passphrase to decrypt it"

/** `xtra import-age`: the imported identity is sealed into the installation's envelope. */
internal const val XTRA_PASSPHRASE_IMPORT_AGE_REASON =
    "importing an age identity needs the installation's passphrase to seal it"

/** `xtra init-tink`: the fresh keyset is sealed under the installation's passphrase. */
internal const val XTRA_PASSPHRASE_INIT_TINK_REASON = "generating a tink keyset needs a passphrase to seal it"

/**
 * The X-tra passphrase, resolved through the same chain as the vault's: env, a systemd
 * credential, the unlocked vault's `.xtra` entry (released by `vault.unlock`, issue#796), the unlock
 * helper (secret kind `xtra`), then a console prompt. [reason] says why it is needed, in the refusal.
 */
internal fun Main.xtraPassphrase(reason: String = XTRA_PASSPHRASE_PROFILE_REASON): CharArray =
    xtraPassphrase(effectivePassphraseSources(), reason)

internal fun Main.xtraPassphrase(sources: PassphraseSources, reason: String = XTRA_PASSPHRASE_PROFILE_REASON): CharArray =
    when (val resolution = resolvePassphrase(
        secretKind = "xtra",
        envName = XTRA_PASSPHRASE_ENV,
        credentialName = FrozenNames.SYSTEMD_CREDENTIAL_XTRA_PASS,
        configDir = baseConfigDir,
        helperConfig = rawGeneral().unlock_helper,
        prompt = "X-tra passphrase: ",
        sources = PassphraseSources(
            env = sources.env,
            helper = sources.helper,
            consolePresent = sources.consolePresent,
            consoleRead = sources.consoleRead,
            vaultSecret = {
                loadVaultForXtra(sources)
                vaultXtraPassphrase()
            },
        ),
    )) {
        is PassphraseResolution.Secret -> resolution.chars
        is PassphraseResolution.Refused ->
            if (isNonInteractive) {
                throw LifecycleError(
                    "xtra_passphrase_required",
                    "$reason but no passphrase is available: ${resolution.detail}; set UNIDRIVE_XTRA_PASS, " +
                        "a systemd credential named ${FrozenNames.SYSTEMD_CREDENTIAL_XTRA_PASS}, `unidrive vault xtra-set`, or [general] unlock_helper",
                )
            } else if (resolution.consoleWasPresent) {
                System.err.println("Error: could not read passphrase.")
                error("no X-tra passphrase available")
            } else if (daemonVaultLocked) {
                error("no X-tra passphrase available: ${resolution.detail}")
            } else {
                System.err.println("Error: $reason but no passphrase is available: ${resolution.detail}.")
                System.err.println(
                    "Configure UNIDRIVE_XTRA_PASS, a systemd credential named ${FrozenNames.SYSTEMD_CREDENTIAL_XTRA_PASS}, " +
                        "`unidrive vault xtra-set`, or [general] unlock_helper (docs/dev/specs/unlock-helper-protocol.md).",
                )
                error("no X-tra passphrase available")
            }
    }

/**
 * Resolves the X-tra passphrase through the chain for [use], its only use, and zeroes it once [use] answered — also
 * when it throws (#1322). Every source of the chain hands a fresh array, so the one zeroed is never a caller's copy.
 * [reason] says why it is needed, in the refusal, as for [xtraPassphrase].
 */
internal inline fun <T> Main.withXtraPassphrase(reason: String = XTRA_PASSPHRASE_PROFILE_REASON, use: (CharArray) -> T): T {
    val passphrase = xtraPassphrase(reason)
    try {
        return use(passphrase)
    } finally {
        passphrase.fill('\u0000')
    }
}

/** The reserved vault entry that holds the X-tra passphrase; not a valid profile name, so no profile can collide with it. */
internal const val XTRA_VAULT_ENTRY = Vault.XTRA_ENTRY

/** The field of [XTRA_VAULT_ENTRY] that holds the passphrase. */
internal const val XTRA_VAULT_FIELD = "passphrase"

/** A fresh copy of the X-tra passphrase in the in-memory vault data, or null while the vault is locked, not loaded, or holds none. */
internal fun Main.vaultXtraPassphrase(): CharArray? =
    vaultDataCache?.get(XTRA_VAULT_ENTRY)?.get(XTRA_VAULT_FIELD)?.takeIf { it.isNotEmpty() }?.toCharArray()

/**
 * A one-shot CLI process (not a daemon, whose vault data is already there or deliberately locked) has not read the
 * vault when the X-tra step asks for its `.xtra` entry: read it when the vault's passphrase is available without a
 * prompt (environment, systemd credential, unlock helper), so the CLI and the daemon agree on what "this
 * installation's passphrase" is (issue#796). Any failure leaves the vault step out; the rest of the chain answers.
 */
private fun Main.loadVaultForXtra(sources: PassphraseSources) {
    if (vaultDataCache != null || daemonVaultLocked) return
    val vault = Vault(baseConfigDir.resolve("vault.enc"))
    if (!vault.exists()) return
    val passphrase = vaultPassphraseNoPrompt(sources) ?: return
    runCatching { vault.read(passphrase) }.onSuccess { vaultDataCache = it }
    passphrase.fill('\u0000')
}

private fun Main.vaultPassphraseNoPrompt(sources: PassphraseSources): CharArray? =
    (
        resolvePassphrase(
            secretKind = "vault",
            envName = VAULT_PASSPHRASE_ENV,
            credentialName = FrozenNames.SYSTEMD_CREDENTIAL_VAULT_PASS,
            configDir = baseConfigDir,
            helperConfig = rawGeneral().unlock_helper,
            prompt = "Vault passphrase: ",
            sources = PassphraseSources(env = sources.env, helper = sources.helper, consolePresent = { false }),
        ) as? PassphraseResolution.Secret
    )?.chars

/** Returns the exit status after bringing the optional vaulted copy in step with the re-wrapped key. */
@Suppress("TooGenericExceptionCaught") // any failure after the key was re-wrapped needs the same recovery command
internal fun Main.updateVaultXtraAfterChange(
    newPassphrase: CharArray,
    sources: PassphraseSources = PassphraseSources(),
    vault: Vault = Vault(baseConfigDir.resolve("vault.enc")),
): Int {
    try {
        if (!vault.exists()) return 0
        val passphrase = vaultPassphraseNoPrompt(sources)
            ?: return vaultXtraUpdateFailed("the vault passphrase is unavailable without a prompt")
        try {
            ConfigFileTransaction.withLock(baseConfigDir.resolve("config.toml")) {
                if (!vault.exists()) return@withLock
                val data = vault.read(passphrase)
                if (XTRA_VAULT_ENTRY in data) {
                    val outcome = vault.writeReporting(passphrase, setVaultXtraPassphrase(data, String(newPassphrase)))
                    println("Updated the vault's X-tra passphrase.")
                    // #1386: the entry is updated; a stale marker that stays is a warning, not the recovery message.
                    warnIfMarkerStale(outcome.markerStale)
                }
            }
        } finally {
            passphrase.fill('\u0000')
        }
        return 0
    } catch (e: Exception) {
        return vaultXtraUpdateFailed(e.javaClass.simpleName)
    }
}

private fun vaultXtraUpdateFailed(reason: String): Int {
    System.err.println(
        "Error: the X-tra key file already changed, but its vaulted passphrase could not be updated ($reason). " +
            "Update it with: unidrive vault xtra-set",
    )
    return 1
}
