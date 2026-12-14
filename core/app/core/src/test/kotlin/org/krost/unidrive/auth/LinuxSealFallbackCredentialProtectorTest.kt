package org.krost.unidrive.auth

import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import org.krost.unidrive.testing.FakeSecretService
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #1295: the Internxt mnemonic on Linux. The Secret Service stays the strict home of an unsealed credential and never
 * falls back to a plain file. With credential sealing on and no Secret Service, the vault-key seal over the owner-only
 * file takes it, as it does for the OAuth tokens. A fake store throughout; no test reaches a real keyring.
 */
class LinuxSealFallbackCredentialProtectorTest {
    @Serializable
    private data class Mnemonic(val words: String)

    private val dir: Path = TestScratch.directory("linux-seal-fallback")
    private val store = FakeSecretService()
    private val secret = Mnemonic("synthetic mnemonic words for the fallback test")
    private val file: Path get() = dir.resolve("credentials.json")
    private var sealKey: CredentialSealKey? = null

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun protector() = KeyedCredentialProtector(LinuxSealFallbackCredentialProtector(store, { sealKey?.enabled == true }) { store.state }) { CredentialSeal.Snapshot(sealKey) }

    private fun credentials() = CredentialStore(dir, "credentials.json", serializer<Mnemonic>(), protector = protector())

    private fun sealingOn() {
        sealKey = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)
    }

    // #1412 F5: the probe writes to the keyring; it is asked once, not on every read and write.
    @Test
    fun `the store is probed once, not on every read and write`() {
        var probes = 0
        val fallback = LinuxSealFallbackCredentialProtector(store, { true }) { probes++; SecretServiceState.NO_SESSION_BUS }

        repeat(3) { fallback.decode("/id", "plain") }
        fallback.protect("/id", "plain")

        assertEquals(1, probes)
    }

    @Test
    fun `after a LOCKED answer the Internxt fallback does not probe again`() {
        var now = 0L
        var probes = 0
        val fallback = LinuxSealFallbackCredentialProtector(store, { true }, retryNoAfterMs = 1_000, clock = { now }) { probes++; SecretServiceState.LOCKED }

        repeat(3) {
            now += 5_000
            fallback.decode("/id", "plain")
        }

        assertEquals(1, probes)
    }

    // #1412 R2: a store entry read back drops a kept LOCKED.
    @Test
    fun `a store entry read back drops a kept LOCKED in the Internxt fallback`() {
        val reference = store.protect("/id", "words")
        var probes = 0
        val fallback = LinuxSealFallbackCredentialProtector(store, { true }) { probes++; SecretServiceState.LOCKED }
        fallback.decode("/id", "plain")

        fallback.decode("/id", reference)
        fallback.decode("/id", "plain")

        assertEquals(2, probes)
    }

    // #1412 F5: a mnemonic sealed over a Secret Service entry takes the entry with it at sign-out, or the sign-out fails.
    @Test
    fun `a sign-out under a locked keyring of a mnemonic kept in the store fails rather than orphan its entry`() {
        sealingOn()
        credentials().saveReplacingSealed(secret)
        assertTrue(Files.readString(file).startsWith(KeyedCredentialProtector.PREFIX + LinuxSecretServiceCredentialProtector.STORED_PREFIX))
        store.locked = true

        assertFailsWith<CredentialBackendUnavailableException> { credentials().delete() }

        assertTrue(Files.exists(file), "the file stays with its entry")
        assertTrue(store.secrets.isNotEmpty())
    }

    @Test
    fun `sealing on and no Secret Service, the mnemonic is kept sealed in the owner-only file`() {
        store.reachable = false
        sealingOn()

        credentials().saveReplacingSealed(secret)

        val onDisk = Files.readString(file)
        assertTrue(onDisk.startsWith(KeyedCredentialProtector.PREFIX), "sealed: ${onDisk.take(24)}")
        assertFalse(secret.words in onDisk, "the mnemonic is not readable in the file")
        assertEquals(secret, credentials().load())
    }

    @Test
    fun `sealing off and no Secret Service, the write is refused and the error names the vault seal`() {
        store.reachable = false

        val e = assertFailsWith<CredentialBackendUnavailableException> { credentials().saveReplacingSealed(secret) }

        assertTrue("vault seal-credentials on" in e.message.orEmpty(), e.message)
        assertFalse(Files.exists(file), "nothing is written")
    }

    @Test
    fun `sealing on with a Secret Service, the mnemonic still goes into the store under the seal`() {
        sealingOn()

        credentials().saveReplacingSealed(secret)

        assertTrue(Files.readString(file).startsWith(KeyedCredentialProtector.PREFIX + LinuxSecretServiceCredentialProtector.STORED_PREFIX))
        assertEquals(secret, credentials().load())
    }

    @Test
    fun `a sealed value held in the Secret Service is read from the store, whatever the probe says`() {
        sealingOn()
        credentials().saveReplacingSealed(secret)
        store.reachable = false

        assertFailsWith<CredentialBackendUnavailableException> { credentials().load() }
    }

    @Test
    fun `signing out on a host without a Secret Service does not fail over the missing store`() {
        store.reachable = false
        sealingOn()
        credentials().saveReplacingSealed(secret)

        protector().delete(file.toString())
    }

    @Test
    fun `Linux builds the fallback protector for Internxt, other systems the strict one`() {
        assertIs<LinuxSealFallbackCredentialProtector>(CredentialProtectors.internxtPlatform("Linux"))
        assertFalse(CredentialProtectors.internxtPlatform("Windows 11") is LinuxSealFallbackCredentialProtector)
    }
}
