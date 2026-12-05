package org.krost.unidrive.cli

import org.krost.unidrive.io.setPosixPermissionsIfSupported
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.PresenceProofs
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature

/**
 * The presence guard of the CLI commands, under test: a config directory with an enrolled anchor, a helper file the trust
 * check accepts, and [CliPresenceHooks.sign] standing in for the helper process (the Windows helper's `sign` op cannot
 * run here). [messages] records what the helper was asked to sign.
 */
internal class PresenceFixture(
    private val configDir: Path,
) {
    val messages = mutableListOf<ByteArray>()

    /** The `[general]` table: [policy] (null leaves the key out), and the helper path unless [helper] is false. */
    fun general(
        policy: String?,
        helper: Boolean = true,
    ): String {
        val helperFile = configDir.resolve("helper").also { Files.writeString(it, "x"); setPosixPermissionsIfSupported(it) }
        return listOfNotNull(
            "[general]",
            policy?.let { "require_presence = \"$it\"" },
            if (helper) "unlock_helper = \"${helperFile.toString().replace('\\', '/')}\"" else null,
        ).joinToString("\n") + "\n"
    }

    fun enroll(profile: String) {
        Files.createDirectories(configDir.resolve(profile))
        Files.writeString(configDir.resolve(profile).resolve(PresenceProofs.ANCHOR_FILE), IpcAuth.encode(pair.public.encoded) + "\n")
    }

    /** The helper approves every prompt: it signs what it is handed. */
    fun approves() {
        CliPresenceHooks.sign = { _, _, message -> messages += message; UnlockHelper.SignResult.Signed(sign(message)) }
    }

    /** The helper approves, but signs [forged] of the message it was handed instead (a proof for something else). */
    fun signsInstead(forged: (message: String) -> String) {
        CliPresenceHooks.sign = { _, _, message ->
            messages += message
            UnlockHelper.SignResult.Signed(sign(forged(String(message)).toByteArray()))
        }
    }

    fun mustNotBeCalled() {
        CliPresenceHooks.sign = { _, _, _ -> error("the helper must not be called") }
    }

    fun close() {
        CliPresenceHooks.sign = { helper, keyring, message -> UnlockHelper.sign(helper, keyring, message) }
    }

    fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withRSA").run {
            initSign(pair.private)
            update(message)
            sign()
        }

    private companion object {
        val pair: KeyPair by lazy { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() }
    }
}

/** The signed message with its params hash replaced by the hash of [params]: a proof for other flags, same nonce. */
internal fun String.withParamsHash(params: kotlinx.serialization.json.JsonObject): String {
    val parts = split("|")
    return (parts.take(3) + PresenceProofs.paramsHash(params) + parts.drop(4)).joinToString("|")
}
