package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.ProviderFactory
import org.krost.unidrive.ProviderRegistry
import org.krost.unidrive.internxt.InternxtConfig
import org.krost.unidrive.internxt.authenticateInternxt
import org.krost.unidrive.internxt.model.InternxtCredentials
import org.krost.unidrive.sync.ConfigSecrets
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.NoDefaultProfileException
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.isValidProfileName
import java.nio.file.Files
import java.nio.file.Path

/**
 * A refusal of a lifecycle command (`profile add`, `auth begin/complete/login`), machine-readable:
 * [token] is the stable identifier a front-end switches on, [message] is for a human. Neither ever
 * carries a secret, a password, a TOTP code or a token.
 */
internal class LifecycleError(
    val token: String,
    message: String,
    cause: Throwable? = null,
    /** Extra keys of the JSON refusal next to `ok`, `error` and `message` (counts only, never a secret). */
    val details: JsonObject = JsonObject(emptyMap()),
    /** The process exit code of this refusal where it is not the usual 1 (#845: the human-mode code, kept in `--json`). */
    val exitCode: Int = 1,
) : Exception(message, cause)

/** One compact JSON object on stdout. Anything else on stdout would break a front-end's parser. */
internal fun emitJson(obj: JsonObject) = println(obj.toString())

/** The `{"ok":false,"error":token,"message":...}` reply. */
internal fun lifecycleErrorJson(e: LifecycleError): JsonObject =
    buildJsonObject {
        put("ok", false)
        put("error", e.token)
        put("message", e.message ?: e.token)
        for ((key, value) in e.details) put(key, value)
    }

/** Test seams of the lifecycle commands; production uses the defaults and never reassigns them. */
internal object LifecycleHooks {
    /** The provider factory of a profile type. */
    var factoryFor: (String) -> ProviderFactory? = { ProviderRegistry.get(it) }

    /** The provider of a profile for `auth check`: the real one, with the vault merge, built from the config. */
    var providerFor: (Main, ProfileTarget) -> org.krost.unidrive.CloudProvider = { main, target -> main.createProviderForName(target.name) }

    /** The Internxt login (the library entry point, no console). */
    var internxtLogin: suspend (InternxtConfig, String, String, String?) -> InternxtCredentials =
        { config, email, password, tfa -> authenticateInternxt(config, email, password, tfa) }

    /** Waits between two polls of `auth complete --wait`. */
    var sleepSeconds: (Long) -> Unit = { Thread.sleep(it * 1000) }

    /** An environment variable of the process. */
    var env: (String) -> String? = { System.getenv(it) }

    /** The decoded reader of an interactive terminal, or null when input is piped or redirected. */
    var terminalPassword: () -> TerminalInput? = { systemTerminalInput() }
}

/** The console's decoded input: an echoed line or a masked secret; null at end of input. */
internal interface TerminalInput {
    fun readLine(): String?
    fun readPassword(): CharArray?
}

/**
 * The system console as a [TerminalInput], only when it is a real terminal. JDK 22+ hands out a
 * [java.io.Console] even when the streams are redirected, so [java.io.Console.isTerminal] decides.
 */
private fun systemTerminalInput(): TerminalInput? {
    val console = System.console() ?: return null
    if (!console.isTerminal) return null
    return object : TerminalInput {
        override fun readLine(): String? = console.readLine()
        override fun readPassword(): CharArray? = console.readPassword()
    }
}

/** The profile a lifecycle command acts on. */
internal class ProfileTarget(
    val name: String,
    val type: String,
    val profileDir: Path,
    // The profile's config without its passwords and secrets: what a sign-in may need before any token
    // exists (Dropbox's app key).
    val properties: Map<String, String?> = emptyMap(),
)

private val SECRET_PROPERTY_KEYS = setOf("password", "secret_access_key", "client_secret")

/**
 * Resolves the profile without ever exiting the JVM or prompting: the explicit [profileOption], else
 * the global `-p`, else `[general] default_profile`, else the only configured profile. A name that is not a configured profile is
 * refused; the type is the profile's `type`.
 */
internal fun resolveProfileTarget(
    main: Main,
    profileOption: String?,
): ProfileTarget {
    val baseDir = main.configBaseDir()
    val configPath = baseDir.resolve("config.toml")
    if (!Files.exists(configPath)) {
        throw LifecycleError("config_not_found", "no config.toml in $baseDir")
    }
    val raw =
        try {
            SyncConfig.parseRaw(Files.readString(configPath), configPath.toString())
        } catch (_: Exception) {
            // The parser's message can quote the offending config line, which may hold a credential.
            throw LifecycleError("config_invalid", "config.toml could not be parsed")
        }
    val name =
        profileOption ?: main.provider
            ?: try {
                SyncConfig.resolveDefaultProfile(raw)
            } catch (e: NoDefaultProfileException) {
                throw LifecycleError("no_default_profile", e.message ?: "no default profile", e)
            }
    if (!isValidProfileName(name)) {
        throw LifecycleError("invalid_profile_name", "'$name' is not a valid profile name")
    }
    val rp = raw.providers[name] ?: throw LifecycleError("profile_not_found", "profile '$name' is not configured")
    // issue#786: the config's secret fields are protected at rest; the sign-in flow needs the real values
    // (Dropbox's app key). The SECRET_PROPERTY_KEYS strip happens after decoding, so its three keys never
    // reach the flow either way.
    // #859: a sealed value decodes only after the vault is open (a locked one refuses typed, exit 78).
    if (rp.hasSealedSecretField()) main.openVaultForSealedConfig()
    val properties = main.rawProviderToProperties(ConfigSecrets.decode(rp, name, configPath)).filterKeys { it !in SECRET_PROPERTY_KEYS }
    return ProfileTarget(name, rp.type ?: name, baseDir.resolve(name), properties)
}

/**
 * Runs [block] holding the profile's process lock, like the console `auth`, but a lock held by a
 * daemon or a sync is a `profile_in_use` reply instead of an exit. Creates the profile folder
 * owner-only when it does not exist yet.
 */
internal fun <T> withProfileLock(
    target: ProfileTarget,
    block: () -> T,
): T = withProfileLockOrDaemon(target, viaDaemon = null, local = block)

/**
 * [withProfileLock], except that a profile held by a running daemon is not refused when [viaDaemon] is given: the
 * step is handed to that daemon over its IPC socket (the sign-in steps, archive#813), and its answer is the result. A
 * daemon that does not answer is `profile_in_use`, unless it let go of the profile meanwhile: then [local] runs here,
 * under the lock. A sync, or a holder that is not known, is `profile_in_use` as before.
 */
internal fun <T> withProfileLockOrDaemon(
    target: ProfileTarget,
    viaDaemon: ((IpcEndpoint) -> T?)?,
    local: () -> T,
): T {
    requireOwnerOnlyProfileDir(target)
    val lock = ProcessLock(target.profileDir.resolve(".lock"))
    if (!lock.tryLock(ProcessLock.Mode.SYNC)) {
        val holder = lock.readLiveHolderInfo()?.mode
        if (holder != ProcessLock.Mode.DAEMON || viaDaemon == null) throw profileInUse(target, holder)
        val endpoint = IpcEndpoint(LogoutHooks.socketPath(target.name), target.profileDir, target.name)
        viaDaemon(endpoint)?.let { return it }
        if (!lock.tryLock(ProcessLock.Mode.SYNC)) {
            throw LifecycleError("profile_in_use", "profile '${target.name}' is in use by a running daemon that did not answer; stop it first")
        }
    }
    try {
        return local()
    } finally {
        lock.unlock()
    }
}

private fun requireOwnerOnlyProfileDir(target: ProfileTarget) {
    try {
        Files.createDirectories(target.profileDir)
        org.krost.unidrive.io.OwnerOnly
            .requireDirectory(target.profileDir)
    } catch (e: java.io.IOException) {
        throw LifecycleError("permissions_failed", "the profile folder could not be made owner-only: ${e.javaClass.simpleName}")
    }
}

private fun profileInUse(
    target: ProfileTarget,
    holder: ProcessLock.Mode?,
): LifecycleError {
    val by =
        when (holder) {
            ProcessLock.Mode.DAEMON -> "a running daemon"
            ProcessLock.Mode.SYNC -> "a running sync"
            else -> "another Universal Drive process"
        }
    return LifecycleError("profile_in_use", "profile '${target.name}' is in use by $by; stop it first")
}
