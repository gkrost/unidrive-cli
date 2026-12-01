package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.auth.AtRestProtection
import org.krost.unidrive.auth.CredentialProtectors
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.LinuxAtRestCredentialProtector
import org.krost.unidrive.io.VAULT_PASSPHRASE_ENV
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.Vault
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException

/*
 * #1175, #1178: a command that writes a credential in this process (`profile add`, and the sign-in steps when no daemon
 * holds the profile) opens the vault first, so that with sealing on the credential is written sealed at once, not at
 * the next unlocked start. And it says so when the credential got less than it should have: not sealed although sealing
 * is on, or plain text on a Linux host whose Secret Service did not answer.
 */

/**
 * Sealing is evidently on in [baseDir]: the vault exists and something is sealed under its key already. The vault's
 * own switch is inside the vault, so this is what a process that has not opened it can know.
 */
internal fun sealingIndicated(baseDir: Path): Boolean = Files.exists(baseDir.resolve("vault.enc")) && anyCredentialsSealed(baseDir)

/**
 * Opens the vault and installs its seal key when this process has none yet, and answers whether sealing is on now. The
 * passphrase comes from the environment variable or the systemd credential, which ask nobody; the unlock helper and the
 * console prompt are used only when sealing is [sealingIndicated], so a vault with sealing off never prompts here.
 * Never throws and never exits: a vault that does not open leaves the credential to be sealed by the next unlocked
 * process, as before.
 */
internal fun Main.openVaultForSealing(): Boolean {
    CredentialSeal.current()?.let { return it.enabled }
    val vault = Vault(baseConfigDir.resolve("vault.enc"))
    if (!vault.exists() || daemonVaultLocked) return false
    val indicated = sealingIndicated(baseConfigDir)
    val chain = effectivePassphraseSources()
    val sources =
        if (indicated) {
            chain
        } else {
            PassphraseSources(
                env = chain.env,
                consolePresent = { false },
                consoleRead = { null },
                helper = chain.helper,
                readCredential = chain.readCredential,
            )
        }
    // The systemd credential file is read inside the chain: one that is unreadable, or gone since it was found, is the
    // same as no source answering, not a failure of the write.
    val resolution =
        try {
            resolvePassphrase(
                secretKind = "vault",
                envName = VAULT_PASSPHRASE_ENV,
                credentialName = "unidrive-vault-pass",
                configDir = baseConfigDir,
                helperConfig = if (indicated) rawGeneral().unlock_helper else null,
                prompt = "Vault passphrase: ",
                sources = sources,
            )
        } catch (_: java.io.IOException) {
            return false
        }
    val passphrase = (resolution as? PassphraseResolution.Secret)?.chars ?: return false
    try {
        val data = vault.readTruncatedAsFailed(passphrase)
        installCredentialSeal(data)
        vaultDataCache = data
    } catch (_: GeneralSecurityException) {
        return false
    } catch (_: java.io.IOException) {
        return false
    } catch (_: IllegalArgumentException) {
        return false
    } finally {
        passphrase.fill('\u0000')
    }
    return CredentialSeal.current()?.enabled == true
}

/**
 * Whether a credential written now should end up sealed: the seal key's own switch once the vault is open here, else
 * whether sealing is [sealingIndicated].
 */
internal fun Main.sealingExpected(): Boolean = CredentialSeal.current()?.enabled ?: sealingIndicated(baseConfigDir)

/**
 * The notes on a credential [what] that was just written with [written] protection: one when it is not sealed although
 * sealing is on, one when it is plain text because no Secret Service answered. Names files and fields, never a value.
 */
internal fun protectionNotes(
    what: String,
    written: AtRestProtection?,
    sealingExpected: Boolean,
    // A Secret Service was to be asked: the host's at-rest default is the Linux one (#1174).
    storeExpected: Boolean = CredentialProtectors.atRestDefaultOrNull() is LinuxAtRestCredentialProtector,
): List<String> =
    when {
        written == null || written == AtRestProtection.SEALED -> emptyList()
        sealingExpected ->
            listOf(
                "$what is not sealed yet: the vault could not be opened here (no passphrase source answered); it is sealed " +
                    "when a process that has unlocked the vault reads it next (the daemon's start or vault.unlock)",
            )
        written == AtRestProtection.PLAINTEXT && storeExpected ->
            listOf(
                "$what is stored as plain text in an owner-only file: no Secret Service answered and credential sealing is " +
                    "not on (install libsecret-tools and unlock the keyring, or turn on `vault seal-credentials`; see `unidrive doctor`)",
            )
        else -> emptyList()
    }

/** The weakest protection of [profile]'s non-empty secret fields in config.toml; null when it has none. */
internal fun configSecretProtection(
    configPath: Path,
    profile: String,
): AtRestProtection? {
    val rp = runCatching { SyncConfig.parseRaw(Files.readString(configPath)).providers[profile] }.getOrNull() ?: return null
    return listOfNotNull(rp.access_key_id, rp.secret_access_key, rp.password, rp.client_id, rp.client_secret)
        .filter { it.isNotEmpty() }
        .map(AtRestProtection::of)
        .maxByOrNull { it.ordinal }
}

/**
 * A `profile add` reply with a `warnings` entry when the new profile's secret fields in [configPath] are not as protected
 * as they should be ([protectionNotes]); the other warnings stay as they were.
 */
internal fun JsonObject.withProtectionNotes(
    configPath: Path,
    sealingExpected: Boolean,
): JsonObject {
    val profile = (this["profile"] as? JsonPrimitive)?.content ?: return this
    val notes = protectionNotes("the secret fields of profile '$profile' in config.toml", configSecretProtection(configPath, profile), sealingExpected)
    if (notes.isEmpty()) return this
    val earlier = (this["warnings"] as? JsonArray).orEmpty()
    return JsonObject(this + ("warnings" to JsonArray(earlier + notes.map(::JsonPrimitive))))
}

/** The credential files a sign-in writes (the token, or Internxt's credentials), as their protection says. */
internal fun signedInProtection(profileDir: Path): AtRestProtection? =
    listOf("token.json", "credentials.json").firstNotNullOfOrNull { AtRestProtection.ofFile(profileDir.resolve(it)) }

/** The pending sign-in files the providers keep in the profile folder (OneDrive's device flow, Dropbox's PKCE flow). */
private val PENDING_FLOW_FILES = listOf("device-flow.json", "pending_dropbox_flow.json")

/** The weakest protection of the pending sign-in files in [profileDir]; null when the step left none. */
internal fun pendingFlowProtection(profileDir: Path): AtRestProtection? =
    PENDING_FLOW_FILES.mapNotNull { AtRestProtection.ofFile(profileDir.resolve(it)) }.maxByOrNull { it.ordinal }

/**
 * [step], a sign-in step run in this process, with the vault opened first (#1178) and a `warnings` member when what it
 * stored is not as protected as it should be: the credential once the step stored one (`status` `authenticated`), else
 * the pending flow state a `begin` or a still-pending `complete` left in the profile folder (none left, none reported).
 */
internal fun Main.signInSealed(
    target: ProfileTarget,
    step: () -> JsonObject,
): JsonObject {
    openVaultForSealing()
    val expected = sealingExpected()
    val reply = step()
    val notes =
        if ((reply["status"] as? JsonPrimitive)?.content == "authenticated") {
            protectionNotes("the new credential of profile '${target.name}'", signedInProtection(target.profileDir), expected)
        } else {
            protectionNotes("the pending sign-in of profile '${target.name}'", pendingFlowProtection(target.profileDir), expected)
        }
    return if (notes.isEmpty()) reply else JsonObject(reply + ("warnings" to JsonArray(notes.map(::JsonPrimitive))))
}
