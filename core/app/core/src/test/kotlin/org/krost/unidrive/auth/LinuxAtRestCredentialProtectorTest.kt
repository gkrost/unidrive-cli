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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1174: the Linux at-rest default of the OneDrive and Dropbox tokens (and of config.toml's secret fields, #1175): the
 * Secret Service where one answers, the owner-only file where none does, and a plaintext file moved into the store by
 * the next process that reads it with one. A fake store throughout; no test reaches a real keyring.
 */
class LinuxAtRestCredentialProtectorTest {
    @Serializable
    private data class Tok(val access: String, val refresh: String)

    private val dir: Path = TestScratch.directory("linux-at-rest")
    private val store = FakeSecretService()
    private val token = Tok("access-token-value", "refresh-token-secret")
    private val file: Path get() = dir.resolve("token.json")
    private var sealKey: CredentialSealKey? = null

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun tokenStore(protector: CredentialProtector) = CredentialStore(dir, "token.json", serializer<Tok>(), protector = protector)

    /** The token protector the Linux default builds: the vault-key seal over the at-rest default. */
    private fun sealable(atRest: LinuxAtRestCredentialProtector = store.atRest()) = KeyedCredentialProtector(atRest) { CredentialSeal.Snapshot(sealKey) }

    /** No file under the profile folder holds [secret] (no temp file, no backup, no old copy). */
    private fun assertNowhereOnDisk(secret: String) {
        Files.walk(dir).use { paths ->
            paths.filter(Files::isRegularFile).forEach { p ->
                assertFalse(secret in Files.readString(p), "$secret is on disk in ${p.fileName}")
            }
        }
    }

    @Test
    fun `the Linux at-rest default is the Secret Service with a fallback, and none when it is switched off`() {
        assertIs<LinuxAtRestCredentialProtector>(CredentialProtectors.atRestDefaultOrNull("Linux", secretService = true))
        assertNull(CredentialProtectors.atRestDefaultOrNull("Linux", secretService = false))
        assertNull(CredentialProtectors.atRestDefaultOrNull("Linux", vmName = "Dalvik", vendor = "The Android Project", secretService = true))
        assertIs<KeyedCredentialProtector>(CredentialProtectors.sealableAtRestDefault("Linux", secretService = true))
    }

    @Test
    fun `a fresh token goes into the Secret Service and the file holds only the reference`() {
        tokenStore(sealable()).saveReplacingSealed(token)

        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.ofFile(file))
        assertNowhereOnDisk("refresh-token-secret")
        assertEquals(token, tokenStore(sealable()).load())
    }

    @Test
    fun `a plaintext token file is moved into the Secret Service by the next read and no old copy stays`() {
        tokenStore(OwnerOnlyFileProtector).save(token)
        assertTrue("refresh-token-secret" in Files.readString(file))

        assertEquals(token, tokenStore(sealable()).load())

        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.ofFile(file))
        assertNowhereOnDisk("refresh-token-secret")
        assertTrue(store.secrets.any { "refresh-token-secret" in it })
    }

    @Test
    fun `without a Secret Service the token stays an owner-only file and is not rewritten on every read`() {
        store.reachable = false
        tokenStore(sealable()).save(token)
        val written = Files.readString(file)

        assertEquals(AtRestProtection.PLAINTEXT, AtRestProtection.of(written))
        assertEquals(token, tokenStore(sealable()).load())
        assertEquals(written, Files.readString(file), "nothing better exists: the file is left as it is")
    }

    @Test
    fun `without a Secret Service but with the vault seal on the token is sealed, never plaintext`() {
        store.reachable = false
        sealKey = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)

        tokenStore(sealable()).saveReplacingSealed(token)

        assertEquals(AtRestProtection.SEALED, AtRestProtection.ofFile(file))
        assertNowhereOnDisk("refresh-token-secret")
        assertEquals(token, tokenStore(sealable()).load())
    }

    @Test
    fun `with a Secret Service and the vault seal the store holds only ciphertext`() {
        sealKey = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)

        tokenStore(sealable()).save(token)

        assertTrue(Files.readString(file).startsWith(KeyedCredentialProtector.PREFIX + LinuxSecretServiceCredentialProtector.STORED_PREFIX))
        assertFalse(store.secrets.any { "refresh-token-secret" in it }, "the Secret Service alone does not yield the token")
        assertEquals(token, tokenStore(sealable()).load())
    }

    // Review of #1196: a transient keyring fault must never downgrade a credential to plain text.
    @Test
    fun `a store that answered and then refuses a write fails the write, never writes plaintext`() {
        val atRest = store.atRest()
        tokenStore(sealable(atRest)).save(token)
        val before = Files.readString(file)
        store.failProtects = 1

        assertFailsWith<CredentialBackendUnavailableException> { tokenStore(sealable(atRest)).save(token.copy(access = "rotated")) }

        assertEquals(before, Files.readString(file), "the protected file stays as it was")
        assertNowhereOnDisk("refresh-token-secret")
        assertTrue(atRest.storeAvailable(), "one refused write does not turn the store off")
        tokenStore(sealable(atRest)).save(token.copy(access = "rotated"))
        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.ofFile(file), "the next write goes to the store again")
    }

    @Test
    fun `a file kept in the Secret Service is never replaced by plaintext while the store does not answer`() {
        tokenStore(sealable()).save(token)
        val before = Files.readString(file)
        store.reachable = false

        assertFailsWith<CredentialBackendUnavailableException> {
            tokenStore(sealable()).saveReplacingSealed(token.copy(refresh = "rt-after-refresh"))
        }

        assertEquals(before, Files.readString(file))
        assertNowhereOnDisk("rt-after-refresh")
    }

    @Test
    fun `a no from the store is asked again after a while, so a keyring unlocked later is found`() {
        var now = 0L
        val atRest = LinuxAtRestCredentialProtector(store, retryNoAfterMs = 1_000, clock = { now }) { store.state }
        store.reachable = false
        assertFalse(atRest.storeAvailable())

        store.reachable = true
        now = 500
        assertFalse(atRest.storeAvailable(), "within the window the no is kept")
        now = 1_500
        assertTrue(atRest.storeAvailable(), "after it the store is asked again")
        assertFalse(atRest.decode("/id", "plain").protected, "and a plain value now migrates")
    }

    // #1412 F4 (owner decision 2026-12-14): a locked keyring prompts once per process; a restart asks again.
    @Test
    fun `after a LOCKED answer the store is not probed again for the process`() {
        var now = 0L
        var probes = 0
        val atRest = LinuxAtRestCredentialProtector(store, retryNoAfterMs = 1_000, clock = { now }) { probes++; SecretServiceState.LOCKED }

        repeat(3) {
            now += 5_000
            atRest.decode("/id", "plain")
            runCatching { atRest.protect("/id", "plain") }
            atRest.delete("/id")
        }

        assertEquals(1, probes)
    }

    // #1412 R2: a cached LOCKED must not keep refreshes plain after the keyring was unlocked; a store entry read back
    // proves it open.
    @Test
    fun `a store entry read back drops a kept LOCKED, so the next need asks again`() {
        val reference = store.protect("/id", "secret-value")
        var probes = 0
        val atRest = LinuxAtRestCredentialProtector(store) { probes++; if (probes == 1) SecretServiceState.LOCKED else SecretServiceState.OK }
        assertEquals(SecretServiceState.LOCKED, atRest.state())

        assertEquals("secret-value", atRest.decode("/id", reference).plaintext)

        assertEquals(SecretServiceState.OK, atRest.state())
        assertEquals(2, probes)
    }

    // Review of #1196: the production default (no system property) is the Secret Service on Linux.
    @Test
    fun `without the switch-off property the Linux default is the Secret Service`() {
        val saved = System.getProperty(CredentialProtectors.SECRET_SERVICE_PROPERTY)
        try {
            System.clearProperty(CredentialProtectors.SECRET_SERVICE_PROPERTY)
            assertIs<LinuxAtRestCredentialProtector>(CredentialProtectors.atRestDefaultOrNull("Linux"))
            System.setProperty(CredentialProtectors.SECRET_SERVICE_PROPERTY, "off")
            assertNull(CredentialProtectors.atRestDefaultOrNull("Linux"))
        } finally {
            if (saved == null) System.clearProperty(CredentialProtectors.SECRET_SERVICE_PROPERTY) else System.setProperty(CredentialProtectors.SECRET_SERVICE_PROPERTY, saved)
        }
    }

    @Test
    fun `a Secret Service reference is never read as plaintext, also when the store does not answer`() {
        val reference = store.atRest().protect("/id", "secret-value")
        store.reachable = false

        assertFailsWith<CredentialBackendUnavailableException> { LinuxAtRestCredentialProtector(store) { SecretServiceState.NO_SESSION_BUS }.decode("/id", reference) }
    }

    @Test
    fun `a sign-out on a host without a Secret Service does not fail over the store`() {
        store.reachable = false
        tokenStore(sealable()).save(token)

        tokenStore(sealable()).delete()

        assertFalse(Files.exists(file))
    }

    @Test
    fun `the protection of a stored value is read from its form alone`() {
        assertEquals(AtRestProtection.SEALED, AtRestProtection.of(KeyedCredentialProtector.PREFIX + "x"))
        assertEquals(AtRestProtection.SECRET_SERVICE, AtRestProtection.of(LinuxSecretServiceCredentialProtector.STORED_PREFIX + "x"))
        assertEquals(AtRestProtection.DPAPI, AtRestProtection.of(WindowsDpapiCredentialProtector.PREFIX + "x"))
        assertEquals(AtRestProtection.KEYCHAIN, AtRestProtection.of(MacKeychainCredentialProtector.STORED_PREFIX + "x"))
        assertEquals(AtRestProtection.PLAINTEXT, AtRestProtection.of("{\"refresh\":\"x\"}"))
        assertNull(AtRestProtection.ofFile(dir.resolve("absent.json")))
    }
}
