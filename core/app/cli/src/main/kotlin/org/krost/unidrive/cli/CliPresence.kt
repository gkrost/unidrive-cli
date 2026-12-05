package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.sync.ConfigValueException
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.PresencePolicy
import org.krost.unidrive.sync.PresenceProofs
import org.krost.unidrive.sync.SyncConfig
import java.nio.file.Files
import java.nio.file.Path

/** A presence proof as it goes on the wire: the nonce and the signature, both base64url. */
internal class Proof(
    val nonce: String,
    val signature: String,
) {
    fun toJson(): JsonObject =
        buildJsonObject {
            put("nonce", nonce)
            put("signature", signature)
        }
}

/** The seams of [CliPresence]: the helper's `sign` run and the nonce source. */
internal object CliPresenceHooks {
    var sign: (helper: Path, keyring: Path, message: ByteArray) -> UnlockHelper.SignResult = { helper, keyring, message ->
        UnlockHelper.sign(helper, keyring, message)
    }
    var nonces: () -> ByteArray = { IpcAuth.randomBytes(PresenceProofs.NONCE_BYTES) }
}

/**
 * The presence proof of a guarded CLI command (docs/dev/specs/presence-destructive-verbs-design.md, option B). With no
 * daemon to issue a nonce, the command makes a fresh one itself, has the unlock helper sign the daemon's message format
 * for it, and verifies the signature against the profile's stored anchor before it acts. Refusals are [LifecycleError]s:
 * `presence_declined`, `presence_unavailable`, `presence_invalid`.
 */
internal object CliPresence {
    /**
     * The proof for [verb] over [params] as [profile], or null under `require_presence = "off"` (the helper is not
     * called). The anchor is the one enrolled in the folder of [anchorProfile], which is [profile] unless the command
     * removes another.
     */
    fun proofFor(
        configDir: Path,
        profile: () -> String,
        verb: String,
        params: JsonObject,
        anchorProfile: String? = null,
    ): Proof? {
        if (policyOf(configDir) == PresencePolicy.OFF) return null
        val name = profile()
        val nonce = IpcAuth.encode(CliPresenceHooks.nonces())
        val anchor = anchorOf(configDir, configDir.resolve(anchorProfile ?: name), name)
        return sign(configDir, anchor, PresenceProofs.message(name, verb, PresenceProofs.paramsHash(params), nonce), nonce)
    }

    /**
     * [request] with the `presence` member a running daemon's gate needs: the daemon issues the nonce
     * (`presence.challenge`), the helper signs it, the signature is verified against the daemon's anchor first.
     * Null [ask] results (the daemon went away) refuse with `presence_unavailable`.
     */
    fun attachPresence(
        configDir: Path,
        endpoint: IpcEndpoint,
        request: JsonObject,
        ask: (String) -> JsonObject? = { sendDaemonRequest(endpoint, it, DAEMON_SIGN_IN_TIMEOUT_MS) },
    ): JsonObject {
        val verb = (request["verb"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("a guarded request names its verb")
        val params = JsonObject(request.filterKeys { it != "verb" && it != "presence" })
        val anchor = anchorOf(configDir, endpoint.tokenDir, endpoint.profileName)
        val challenge =
            ask(
                buildJsonObject {
                    put("verb", PresenceProofs.CHALLENGE)
                    put("target", verb)
                    put("params_hash", PresenceProofs.paramsHash(params))
                }.toString(),
            ) ?: throw LifecycleError("presence_unavailable", "the daemon of profile '${endpoint.profileName}' did not answer the presence challenge")
        val nonce =
            (challenge["nonce"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw LifecycleError("presence_unavailable", "the daemon of profile '${endpoint.profileName}' refused the presence challenge")
        val proof = sign(configDir, anchor, PresenceProofs.message(endpoint.profileName, verb, PresenceProofs.paramsHash(params), nonce), nonce)
        return JsonObject(request + ("presence" to proof.toJson()))
    }

    /** `[general] require_presence` of [configDir]'s config; one that cannot be read is refused, never read as off. */
    @Suppress("TooGenericExceptionCaught")
    internal fun policyOf(configDir: Path): PresencePolicy {
        val configFile = configDir.resolve("config.toml")
        if (!Files.exists(configFile)) return PresencePolicy.OFF
        return try {
            PresencePolicy.parse(SyncConfig.parseRaw(Files.readString(configFile), configFile.toString()).general.require_presence)
        } catch (e: ConfigValueException) {
            throw LifecycleError("config_invalid", e.message ?: "[general] require_presence is invalid", e)
        } catch (e: Exception) {
            throw LifecycleError("config_invalid", "config.toml could not be parsed; a destructive command cannot tell whether it needs a presence proof", e)
        }
    }

    private class Anchor(
        val key: java.security.PublicKey,
        val helper: Path,
    )

    private fun anchorOf(
        configDir: Path,
        anchorDir: Path,
        profile: String,
    ): Anchor {
        val configured = generalHelper(configDir) ?: unavailable("no unlock helper is configured ([general] unlock_helper)")
        val helper = Path.of(configured)
        if (!helper.isAbsolute) unavailable("[general] unlock_helper must be an absolute path")
        UnlockHelper.checkConfigured(helper)?.let { unavailable("the unlock helper failed: ${it.code}") }
        val key =
            PresenceProofs.loadAnchor(anchorDir.resolve(PresenceProofs.ANCHOR_FILE))
                ?: unavailable("no presence anchor is enrolled for profile '$profile'")
        return Anchor(key, helper)
    }

    private fun generalHelper(configDir: Path): String? {
        val configFile = configDir.resolve("config.toml")
        return runCatching { SyncConfig.parseRaw(Files.readString(configFile), configFile.toString()).general.unlock_helper }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private fun sign(
        configDir: Path,
        anchor: Anchor,
        message: ByteArray,
        nonce: String,
    ): Proof =
        when (val result = CliPresenceHooks.sign(anchor.helper, configDir.resolve(KEYRING_FILE_NAME), message)) {
            is UnlockHelper.SignResult.Refused ->
                if (result.code == "declined") {
                    throw LifecycleError("presence_declined", "the presence prompt was declined")
                } else {
                    unavailable("the unlock helper answered ${result.code}")
                }
            is UnlockHelper.SignResult.Signed -> {
                if (!PresenceProofs.verifySignature(anchor.key, message, result.signature)) {
                    throw LifecycleError("presence_invalid", "the signature does not verify against the stored presence anchor")
                }
                Proof(nonce, IpcAuth.encode(result.signature))
            }
        }

    private fun unavailable(why: String): Nothing =
        throw LifecycleError("presence_unavailable", "this command needs a presence proof ([general] require_presence), and none can be had: $why")
}
