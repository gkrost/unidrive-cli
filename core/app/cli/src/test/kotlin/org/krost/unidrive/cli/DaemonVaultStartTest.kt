package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.io.setPosixPermissionsIfSupported
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.RawGeneral
import org.krost.unidrive.sync.Vault
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #1046 item 4: a truncated vault.enc is a failed vault read for the daemon's vault verbs, answered as
 * `vault_unlock_failed`, not an exception out of the handler. Temp dirs only.
 */
class DaemonVaultStartTest {
    private lateinit var dir: Path
    private val pass = "truncated-vault-pass-123"

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("unidrive-daemon-vault-")
        Vault(dir.resolve("vault.enc")).init(pass.toCharArray())
        // Shorter than salt, IV and GCM tag together: the vault cannot even be split into its parts.
        Files.write(dir.resolve("vault.enc"), Files.readAllBytes(dir.resolve("vault.enc")).copyOf(10))
    }

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun main() = Main().apply { configDir = dir.toString() }

    @Test
    fun `vault unlock of a truncated vault answers vault_unlock_failed`() = runBlocking {
        val main = main()
        assertIs<VaultUnlockOutcome.Failed>(main.daemonUnlockVault(pass.toCharArray()))
        val vault = assertNotNull(main.daemonVault(DaemonVaultStart.Locked("test")))
        val reply = VaultRpcHandler(vault, failureDelayMs = 0, delayFn = { }).unlockVerb("""{"verb":"vault.unlock","passphrase":"$pass"}""")
        assertEquals(JsonPrimitive("vault_unlock_failed"), (Json.parseToJsonElement(reply) as JsonObject)["error"])
        assertFalse(reply.contains(pass), "the reply must not carry the passphrase")
    }

    @Test
    fun `a rewrite or a passphrase check of a truncated vault is a failure, not an exception`() {
        val main = main()
        assertIs<VaultUnlockOutcome.Failed>(main.rewriteDaemonVault(pass.toCharArray()) { it })
        assertFalse(main.vaultPassphraseMatches(pass.toCharArray()))
    }

    // Only the truncated read is a failed read: an IllegalStateException of the change itself is not swallowed as one.
    @Test
    fun `a rewrite whose change throws IllegalStateException passes it on`() {
        Vault(dir.resolve("vault.enc")).init(pass.toCharArray())
        val thrown = assertFailsWith<IllegalStateException> { main().rewriteDaemonVault(pass.toCharArray()) { error("change refused") } }
        assertEquals("change refused", thrown.message)
    }

    // The daemon start (readVaultForDaemon, which exits the process) relies on this conversion for its decryption-failed line.
    @Test
    fun `the truncated read is a GeneralSecurityException naming the cause`() {
        val thrown = assertFailsWith<GeneralSecurityException> { Vault(dir.resolve("vault.enc")).readTruncatedAsFailed(pass.toCharArray()) }
        assertIs<IllegalStateException>(thrown.cause)
    }

    // #1043: a vault.enc of an unknown format version takes the same clean failed-read path, naming the version.
    @Test
    fun `a vault of an unknown format version is a failed read naming the version`() {
        val path = dir.resolve("vault.enc")
        Vault(path).init(pass.toCharArray())
        Files.write(path, Files.readAllBytes(path).also { it[8] = 9 })
        val thrown = assertFailsWith<GeneralSecurityException> { Vault(path).readTruncatedAsFailed(pass.toCharArray()) }
        assertIs<org.krost.unidrive.io.UnsupportedVaultVersionException>(thrown.cause)
        assertTrue(thrown.message.orEmpty().contains("version 9"), thrown.message)
    }

    // #1096 item 4: the CLI path (loadVaultData) answers a truncated vault.enc like a damaged vault, not with an uncaught exception.
    @Test
    fun `a truncated vault on the CLI path is a clean vault_decrypt_failed refusal`() {
        val main =
            main().apply {
                nonInteractive = true
                passphraseSourcesFactory = { PassphraseSources(env = { if (it == "UNIDRIVE_VAULT_PASS") pass else null }, consolePresent = { false }, consoleRead = { null }) }
            }
        val e = assertFailsWith<LifecycleError> { main.openVaultForSealedConfig() }
        assertEquals("vault_decrypt_failed", e.token)
    }

    // #1544: the daemon start tells the helper who is asking, so the platform prompt can say so.
    @Test
    fun `a daemon start sends the profile and the daemon_start origin to the helper`() {
        Vault(dir.resolve("vault.enc")).init(pass.toCharArray())
        val helperPath = dir.resolve("helper.exe")
        Files.writeString(helperPath, "binary")
        setPosixPermissionsIfSupported(helperPath)
        val contextSeen = arrayOf<UnlockHelper.RequestContext?>(null)
        val main =
            main().apply {
                passphraseSourcesFactory = {
                    PassphraseSources(
                        env = { null },
                        consolePresent = { false },
                        consoleRead = { null },
                        helper = { _, _, _, context ->
                            contextSeen[0] = context
                            UnlockHelper.Result.Secret(pass.toCharArray())
                        },
                    )
                }
            }
        val start = main.resolveDaemonVaultStart(ProfileInfo("work", "localfs", dir.resolve("work"), null), RawGeneral(unlock_helper = helperPath.toString()))
        assertIs<DaemonVaultStart.Ready>(start)
        assertEquals(
            UnlockHelper.RequestContext(profile = "work", origin = UnlockHelper.ORIGIN_DAEMON_START),
            contextSeen[0],
            "the start names its profile and the daemon_start origin",
        )
    }
}
