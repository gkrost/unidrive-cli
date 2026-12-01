package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.KeyedCredentialProtector
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.testing.TestScratch
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1175 review: the best-effort vault open of a credential write never fails the write (an unreadable or vanished
 * systemd credential file), and a pending sign-in that wrote flow state reports its protection like a finished one.
 * Fakes and temp folders only; no keyring, no provider call.
 */
class SealAtWriteFallbackTest {
    private val dir: Path = TestScratch.directory("seal-at-write-fallback")
    private val pass = "seal-vault-pass-123"

    @BeforeTest
    fun setUp() {
        CredentialSeal.clear()
    }

    @AfterTest
    fun tearDown() {
        CredentialSeal.clear()
        dir.toFile().deleteRecursively()
    }

    private fun sealingOnVault() {
        val vault = Vault(dir.resolve("vault.enc"))
        vault.init(pass.toCharArray())
        vault.write(pass.toCharArray(), withCredentialSeal(vault.read(pass.toCharArray()), enabled = true))
        CredentialSeal.clear()
        val other = Files.createDirectories(dir.resolve("other"))
        Files.writeString(other.resolve("token.json"), KeyedCredentialProtector.PREFIX + "c2VhbGVk")
    }

    /** A credential directory that holds the passphrase file; reading it fails with [failure]. */
    private fun mainWithFailingCredentialRead(failure: () -> Throwable): Main {
        val creds = Files.createDirectories(dir.resolve("creds"))
        Files.writeString(creds.resolve("unidrive-vault-pass"), pass)
        return Main().apply {
            configDir = dir.toString()
            passphraseSourcesFactory = {
                PassphraseSources(
                    env = { if (it == "CREDENTIALS_DIRECTORY") creds.toString() else null },
                    consolePresent = { false },
                    consoleRead = { null },
                    readCredential = { throw failure() },
                )
            }
        }
    }

    private fun warnings(reply: JsonObject): String = (reply["warnings"] as? JsonArray)?.joinToString() ?: ""

    @Test
    fun `an unreadable systemd credential file leaves the vault closed and the write goes on with the warning`() {
        sealingOnVault()
        val main = mainWithFailingCredentialRead { AccessDeniedException("unidrive-vault-pass") }
        val target = ProfileTarget("od", "onedrive", Files.createDirectories(dir.resolve("od")))

        assertEquals(VaultOpening.NO_SOURCE, main.openVaultForSealing())
        val reply =
            main.signInSealed(target) {
                Files.writeString(target.profileDir.resolve("token.json"), "{\"accessToken\":\"x\"}")
                buildJsonObject { put("status", "authenticated") }
            }

        assertTrue(Files.exists(target.profileDir.resolve("token.json")), "the step ran")
        assertContains(warnings(reply), "not sealed yet")
    }

    @Test
    fun `a systemd credential file deleted between the check and the read leaves the vault closed and the write goes on with the warning`() {
        sealingOnVault()
        val main = mainWithFailingCredentialRead { NoSuchFileException("unidrive-vault-pass") }
        val target = ProfileTarget("od", "onedrive", Files.createDirectories(dir.resolve("od")))

        assertEquals(VaultOpening.NO_SOURCE, main.openVaultForSealing())
        val reply =
            main.signInSealed(target) {
                Files.writeString(target.profileDir.resolve("token.json"), "{\"accessToken\":\"x\"}")
                buildJsonObject { put("status", "authenticated") }
            }

        assertTrue(Files.exists(target.profileDir.resolve("token.json")), "the step ran")
        assertContains(warnings(reply), "not sealed yet")
    }

    private fun closedVaultMain() =
        Main().apply {
            configDir = dir.toString()
            passphraseSourcesFactory = { PassphraseSources(env = { null }, consolePresent = { false }, consoleRead = { null }) }
        }

    @Test
    fun `a pending auth begin that wrote flow state returns the protection warning`() {
        sealingOnVault()
        val target = ProfileTarget("od", "onedrive", Files.createDirectories(dir.resolve("od")))

        val reply =
            closedVaultMain().signInSealed(target) {
                Files.writeString(target.profileDir.resolve("device-flow.json"), "{\"deviceCode\":\"x\"}")
                buildJsonObject { put("handle", JsonPrimitive("h-1")) }
            }

        assertContains(warnings(reply), "pending sign-in of profile 'od'")
        assertContains(warnings(reply), "not sealed yet")
    }

    @Test
    fun `a still-pending auth complete that wrote flow state returns the protection warning`() {
        sealingOnVault()
        val target = ProfileTarget("db", "dropbox", Files.createDirectories(dir.resolve("db")))

        val reply =
            closedVaultMain().signInSealed(target) {
                Files.writeString(target.profileDir.resolve("pending_dropbox_flow.json"), "{\"verifier\":\"x\"}")
                buildJsonObject { put("status", "pending") }
            }

        assertContains(warnings(reply), "not sealed yet")
    }

    @Test
    fun `a pending auth begin that persisted nothing does not invent a warning`() {
        sealingOnVault()
        val target = ProfileTarget("od", "onedrive", Files.createDirectories(dir.resolve("od")))

        val reply = closedVaultMain().signInSealed(target) { buildJsonObject { put("handle", JsonPrimitive("h-1")) } }

        assertNull(reply["warnings"])
    }
}
