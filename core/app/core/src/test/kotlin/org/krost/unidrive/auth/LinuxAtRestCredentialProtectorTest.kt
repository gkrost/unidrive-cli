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
    private fun sealable(atRest: LinuxAtRestCredentialProtector = store.atRest()) = KeyedCredentialProtector(atRest) { sealKey }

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

    @Test
    fun `a store that refuses the write falls back to the file once and is not asked again in this process`() {
        val atRest = store.atRest()
        store.failProtects = 1

        assertEquals("plain-value", atRest.protect("/id", "plain-value"))

        assertFalse(atRest.storeAvailable())
        assertEquals("other", atRest.protect("/id", "other"))
        assertTrue(atRest.decode("/id", "other").protected, "no store: the value is as protected as it can be")
    }

    @Test
    fun `a Secret Service reference is never read as plaintext, also when the store does not answer`() {
        val reference = store.atRest().protect("/id", "secret-value")
        store.reachable = false

        assertFailsWith<CredentialBackendUnavailableException> { LinuxAtRestCredentialProtector(store) { false }.decode("/id", reference) }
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
