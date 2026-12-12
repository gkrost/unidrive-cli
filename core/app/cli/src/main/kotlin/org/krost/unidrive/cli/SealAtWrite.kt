package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.FrozenNames
import org.krost.unidrive.auth.AtRestProtection
import org.krost.unidrive.auth.CredentialProtectors
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.LinuxAtRestCredentialProtector
import org.krost.unidrive.io.VAULT_PASSPHRASE_ENV
import org.krost.unidrive.sync.ConfigSecrets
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
 * What [openVaultForSealing] found. [why] is the cause a "not sealed yet" note names, null where there is none to name.
 */
internal enum class VaultOpening(val why: String?) {
    SEALING_ON(null),
    SEALING_OFF(null),
    NO_VAULT(null),
    NO_SOURCE("no vault passphrase source answered (UNIDRIVE_VAULT_PASS, the systemd credential, the unlock helper)"),
    WRONG_PASSPHRASE("the vault passphrase given here was refused (check UNIDRIVE_VAULT_PASS or the systemd credential)"),
    UNREADABLE("the vault could not be read"),
    NOT_ASKED("`auth begin` does not open the vault: it stores no credential, only the pending sign-in"),
}

/**
 * Opens the vault and installs its seal key when this process has none yet. The passphrase comes from the environment
 * variable or the systemd credential, which ask nobody; the unlock helper and the console prompt are used only when
 * sealing is [sealingIndicated], so a vault with sealing off never prompts here. Callers ask only when they are about to
 * write a credential. Never throws and never exits: a vault that does not open leaves the credential to be sealed by the
 * next unlocked process, as before.
 */
internal fun Main.openVaultForSealing(): VaultOpening {
    CredentialSeal.current()?.let { return if (it.enabled) VaultOpening.SEALING_ON else VaultOpening.SEALING_OFF }
    val vault = Vault(baseConfigDir.resolve("vault.enc"))
    if (!vault.exists() || daemonVaultLocked) return VaultOpening.NO_VAULT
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
                credentialName = FrozenNames.SYSTEMD_CREDENTIAL_VAULT_PASS,
                configDir = baseConfigDir,
                helperConfig = if (indicated) rawGeneral().unlock_helper else null,
                prompt = "Vault passphrase: ",
                sources = sources,
            )
        } catch (_: java.io.IOException) {
            return VaultOpening.NO_SOURCE
        }
    val passphrase = (resolution as? PassphraseResolution.Secret)?.chars ?: return VaultOpening.NO_SOURCE
    try {
        val data = vault.readTruncatedAsFailed(passphrase)
        installCredentialSeal(data)
        vaultDataCache = data
    } catch (_: javax.crypto.AEADBadTagException) {
        return VaultOpening.WRONG_PASSPHRASE
    } catch (_: GeneralSecurityException) {
        return VaultOpening.UNREADABLE
    } catch (_: java.io.IOException) {
        return VaultOpening.UNREADABLE
    } catch (_: IllegalArgumentException) {
        return VaultOpening.WRONG_PASSPHRASE
    } finally {
        passphrase.fill('\u0000')
    }
    return if (CredentialSeal.current()?.enabled == true) VaultOpening.SEALING_ON else VaultOpening.SEALING_OFF
}

/** Whether `profile add` writes a secret field to config.toml: one from standard input, or a sensitive `--option`. */
internal fun writesConfigSecret(
    secretStdin: Boolean,
    options: List<String>,
): Boolean = secretStdin || options.any { it.substringBefore('=') in ConfigSecrets.SENSITIVE_FIELDS }

/** Whether a profile section [toml] sets a non-empty secret field (the interactive wizard's output). */
internal fun tomlSetsSecret(toml: String): Boolean =
    toml.lineSequence().any { line ->
        val key = line.substringBefore('=', "").trim().trim('"', '\'')
        key in ConfigSecrets.SENSITIVE_FIELDS && line.substringAfter('=').trim().trim('"', '\'').isNotEmpty()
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
    // Why the vault did not open here ([VaultOpening.why]).
    why: String? = VaultOpening.NO_SOURCE.why,
): List<String> =
    when {
        written == null || written == AtRestProtection.SEALED -> emptyList()
        sealingExpected ->
            listOf(
                "$what is not sealed yet: the vault could not be opened here (${why ?: "it did not open"}); it is sealed " +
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
    opening: VaultOpening?,
): JsonObject {
    val profile = (this["profile"] as? JsonPrimitive)?.content ?: return this
    val notes = configSecretNotes(configPath, profile, sealingExpected, opening)
    if (notes.isEmpty()) return this
    val earlier = (this["warnings"] as? JsonArray).orEmpty()
    return JsonObject(this + ("warnings" to JsonArray(earlier + notes.map(::JsonPrimitive))))
}

/** The protection notes of a `profile add` reply, one per line on stderr, for the text mode. */
internal fun printProtectionNotes(reply: JsonObject) {
    val warnings = (reply["warnings"] as? JsonArray).orEmpty()
    warnings.mapNotNull { (it as? JsonPrimitive)?.content }.filter { "sealed yet" in it || "plain text" in it }.forEach {
        System.err.println("Note: $it")
    }
}

/** The [protectionNotes] of [profile]'s secret fields in config.toml. */
internal fun configSecretNotes(
    configPath: Path,
    profile: String,
    sealingExpected: Boolean,
    opening: VaultOpening?,
): List<String> =
    protectionNotes(
        "the secret fields of profile '$profile' in config.toml",
        configSecretProtection(configPath, profile),
        sealingExpected,
        why = opening?.why ?: VaultOpening.NO_SOURCE.why,
    )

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
    // false for `auth begin`: no credential to seal, so no unlock prompt for it; its pending sign-in is still reported.
    openVault: Boolean = true,
    step: () -> JsonObject,
): JsonObject {
    val opening = if (openVault) openVaultForSealing() else VaultOpening.NOT_ASKED
    val expected = sealingExpected()
    val reply = step()
    val notes =
        if ((reply["status"] as? JsonPrimitive)?.content == "authenticated") {
            protectionNotes("the new credential of profile '${target.name}'", signedInProtection(target.profileDir), expected, why = opening.why)
        } else {
            protectionNotes("the pending sign-in of profile '${target.name}'", pendingFlowProtection(target.profileDir), expected, why = opening.why)
        }
    return if (notes.isEmpty()) reply else JsonObject(reply + ("warnings" to JsonArray(notes.map(::JsonPrimitive))))
}
