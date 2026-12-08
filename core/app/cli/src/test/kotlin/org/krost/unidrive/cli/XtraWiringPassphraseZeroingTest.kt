package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.sync.RawProvider
import org.krost.unidrive.testing.TestScratch
import org.krost.unidrive.xtra.XtraKeyManager
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1322 (review round 3): the profile wiring of aes-gcm-sym (the default) and aes-gcm loads the key
 * store under the X-tra passphrase on the first content operation; the passphrase is zeroed once that load answered,
 * also when it throws — as age-v1 and tink-aes-gcm zero their own copy. The double is the chain's console read: it
 * hands a fresh array per read and keeps its reference. If these tests are removed or loosened, every encrypted
 * profile of the two AES algorithms keeps the X-tra passphrase in the heap for the life of the process (the daemon's).
 */
class XtraWiringPassphraseZeroingTest {
    private val pass = "wiring-pass-1234"
    private val dir: Path = TestScratch.directory("xtra-wiring-zero")
    private val handed = mutableListOf<CharArray>()

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun wired(
        algorithm: String,
        answer: String = pass,
    ): CloudProvider {
        val main = Main().also { m ->
            m.passphraseSourcesFactory = {
                PassphraseSources(
                    env = { null },
                    consolePresent = { true },
                    consoleRead = { answer.toCharArray().also { handed += it } },
                )
            }
        }
        return main.wrapWithXtra(
            RawProvider(type = "localfs", mode = "mount", xtra_encryption = true, xtra_algorithm = algorithm),
            FakeCloudProvider(),
            dir.resolve("token.json"),
        )
    }

    private fun roundTrip(xtra: CloudProvider) {
        val plaintext = "zero the passphrase after the load".toByteArray()
        val local = dir.resolve("up.bin").also { Files.write(it, plaintext) }
        runBlocking { xtra.upload(local, "/f.bin") }
        val back = dir.resolve("down.bin")
        runBlocking { xtra.download("/f.bin", back) }
        assertContentEquals(plaintext, Files.readAllBytes(back))
    }

    private fun upload(xtra: CloudProvider) {
        val local = dir.resolve("up.bin").also { Files.writeString(it, "never sealed") }
        runBlocking { xtra.upload(local, "/f.bin") }
    }

    private fun assertHandedZeroed(what: String) {
        assertTrue(handed.isNotEmpty(), "the key store was loaded under the chain's passphrase")
        assertTrue(handed.all { array -> array.all { it == '\u0000' } }, what)
    }

    @Test
    fun `an aes-gcm-sym profile zeroes the passphrase once its key store loaded`() {
        XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).generate(pass.toCharArray())

        roundTrip(wired("aes-gcm-sym"))

        assertHandedZeroed("the passphrase is zeroed after the key store load answered")
    }

    @Test
    fun `an aes-gcm-sym profile whose key store load fails still zeroes the passphrase`() {
        XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).generate(pass.toCharArray())

        assertFails { upload(wired("aes-gcm-sym", answer = "another-pass-5678")) }

        assertHandedZeroed("the passphrase is zeroed even when the key store load throws")
    }

    @Test
    fun `an aes-gcm profile zeroes the passphrase once its key pair loaded`() {
        XtraKeyManager(dir.resolve("xtra.key")).generate(pass.toCharArray())

        roundTrip(wired("aes-gcm"))

        assertHandedZeroed("the passphrase is zeroed after the key pair load answered")
    }

    @Test
    fun `an aes-gcm profile whose key pair load fails still zeroes the passphrase`() {
        XtraKeyManager(dir.resolve("xtra.key")).generate(pass.toCharArray())

        assertFails { upload(wired("aes-gcm", answer = "another-pass-5678")) }

        assertHandedZeroed("the passphrase is zeroed even when the key pair load throws")
    }
}
