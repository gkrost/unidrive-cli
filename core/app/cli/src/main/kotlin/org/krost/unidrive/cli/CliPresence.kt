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
 * The presence proof of a guarded CLI command: a fresh nonce, the daemon's message format signed by the unlock helper and
 * verified against the stored anchor. Refusals: `presence_declined`, `presence_unavailable`, `presence_not_enrolled`
 * (no anchor is enrolled for the profile), `presence_invalid`.
 */
internal object CliPresence {
    /**
     * The proof for [verb] over [params] as [profile], or null under `require_presence = "off"`; the anchor is the one
     * enrolled for [anchorProfile], which defaults to [profile]. [beforePrompt] runs once the policy is known to ask for
     * a proof, before the helper is invoked (a check that must fail before any presence prompt); never under `"off"`.
     */
    fun proofFor(
        configDir: Path,
        profile: () -> String,
        verb: String,
        params: JsonObject,
        anchorProfile: String? = null,
        beforePrompt: () -> Unit = {},
    ): Proof? {
        if (policyOf(configDir, profile) == PresencePolicy.OFF) return null
        beforePrompt()
        val name = profile()
        val nonce = IpcAuth.encode(CliPresenceHooks.nonces())
        val anchor = anchorOf(configDir, configDir.resolve(anchorProfile ?: name), name)
        return sign(configDir, anchor, PresenceProofs.message(name, verb, PresenceProofs.paramsHash(params), nonce), nonce)
    }

    /**
     * [line] as the CLI sends it to the daemon on [endpoint] (gkrost/unidrive-cli#1013): with the proof [attachPresence]
     * gets when `[general] require_presence` guards its verb, else unchanged. A verb no policy guards neither reads the
     * config nor calls the helper. The config dir is the token dir's parent (a profile dir is `<config dir>/<profile>`).
     * Throws [LifecycleError] (`presence_*`, `config_invalid`) when no proof can be had: the request is then not sent.
     */
    fun attachIfGuarded(
        endpoint: IpcEndpoint,
        line: String,
    ): String {
        val request = line.asJsonObjectOrNull() ?: return line
        val verb = (request["verb"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return line
        // ADMIN guards every verb DESTRUCTIVE does, and more.
        if (!PresencePolicy.ADMIN.guards(verb)) return line
        val configDir = endpoint.tokenDir.toAbsolutePath().parent
        if (!policyOf(configDir) { endpoint.profileName }.guards(verb)) return line
        return attachPresence(configDir, endpoint, request).toString()
    }

    /**
     * [request] with the `presence` member a running daemon's gate needs, over a nonce from its `presence.challenge`;
     * a null [ask] result (the daemon went away) is `presence_unavailable`.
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

    /**
     * The `require_presence` of [profile] in [configDir]'s config, as `daemon run` resolves it: the profile's own value
     * (#1553) when set, else `[general]`'s. [profile] is asked only when some profile sets its own value. A value that
     * cannot be read is refused, never read as off.
     */
    @Suppress("TooGenericExceptionCaught")
    internal fun policyOf(
        configDir: Path,
        profile: () -> String,
    ): PresencePolicy {
        val configFile = configDir.resolve("config.toml")
        if (!Files.exists(configFile)) return PresencePolicy.OFF
        val raw =
            try {
                SyncConfig.parseRaw(Files.readString(configFile), configFile.toString())
            } catch (e: Exception) {
                throw LifecycleError("config_invalid", "config.toml could not be parsed; a destructive command cannot tell whether it needs a presence proof", e)
            }
        val name = if (raw.providers.values.any { it.require_presence != null }) profile() else ""
        return try {
            PresencePolicy.effective(raw.general.require_presence, raw.providers[name]?.require_presence, name)
        } catch (e: ConfigValueException) {
            throw LifecycleError("config_invalid", e.message ?: "require_presence is invalid", e)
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
                ?: throw LifecycleError(
                    "presence_not_enrolled",
                    "this command needs a presence proof (require_presence), and no presence anchor is enrolled for profile '$profile'",
                )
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
        throw LifecycleError("presence_unavailable", "this command needs a presence proof (require_presence), and none can be had: $why")
}
