package org.krost.unidrive.sync

import org.krost.unidrive.io.UnsupportedVaultVersionException
import org.krost.unidrive.testing.TestScratch
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * #1043 slice 1: vault.enc carries a versioned envelope (magic, version, KDF id and parameters, all GCM associated
 * data); a file without the magic is the legacy `salt || iv || ct` and still opens. The legacy file and the tag
 * checks are built here from the format alone, independently of [VaultEnvelope].
 */
class VaultEnvelopeTest {
    private val pass = "envelope-pass-123"
    private val data = mapOf("p" to mapOf("password" to "hunter2"))
    private val magic = "UD-VAULT".toByteArray(Charsets.US_ASCII)

    private fun vaultPath(): Path = TestScratch.directory("vault-envelope").resolve("vault.enc")

    private fun pbkdf2(
        salt: ByteArray,
        iterations: Int,
    ) = SecretKeySpec(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pass.toCharArray(), salt, iterations, 256)).encoded,
        "AES",
    )

    // The format every unidrive before #1043 wrote: salt (16) || iv (12) || ciphertext+tag, no associated data.
    private fun legacyBlob(): ByteArray {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, pbkdf2(salt, 600_000), GCMParameterSpec(128, iv))
        return salt + iv + cipher.doFinal(VaultJson.toJson(data).toByteArray(Charsets.UTF_8))
    }

    // Decrypts a v1 body under the file's own key with [aad] as associated data: a header byte changed in [aad] alone
    // fails the tag only if the writer bound it. It bypasses Vault.read because the real parser rejects a changed
    // version or KDF id byte first, with a different error; only the iteration-count test reaches the real tag path.
    private fun openV1With(
        blob: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val iterations = ByteBuffer.wrap(blob, 10, 4).int
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, pbkdf2(blob.copyOfRange(14, 30), iterations), GCMParameterSpec(128, blob.copyOfRange(30, 42)))
        cipher.updateAAD(aad)
        return cipher.doFinal(blob, 42, blob.size - 42)
    }

    private fun writtenV1(): Pair<Path, ByteArray> {
        val path = vaultPath()
        Vault(path).write(pass.toCharArray(), data)
        return path to Files.readAllBytes(path)
    }

    @Test
    fun `a legacy vault without the magic still reads`() {
        val path = vaultPath()
        Files.write(path, legacyBlob())
        assertEquals(data, Vault(path).read(pass.toCharArray()))
    }

    @Test
    fun `the next write rewrites a legacy vault as v1`() {
        val path = vaultPath()
        Files.write(path, legacyBlob())
        val vault = Vault(path)
        vault.write(pass.toCharArray(), vault.read(pass.toCharArray()))
        val blob = Files.readAllBytes(path)
        assertContentEquals(magic, blob.copyOfRange(0, 8))
        assertEquals(1, blob[8].toInt())
        assertEquals(data, vault.read(pass.toCharArray()))
    }

    @Test
    fun `a v1 vault round-trips and names its version, KDF and iteration count`() {
        val (path, blob) = writtenV1()
        assertContentEquals(magic, blob.copyOfRange(0, 8))
        assertEquals(1, blob[8].toInt(), "version")
        assertEquals(1, blob[9].toInt(), "KDF id: PBKDF2-HMAC-SHA256")
        assertEquals(600_000, ByteBuffer.wrap(blob, 10, 4).int)
        assertEquals(data, Vault(path).read(pass.toCharArray()))
    }

    @Test
    fun `a v1 vault with a tampered iteration count fails the tag`() {
        val (path, blob) = writtenV1()
        assertEquals(600_000, ByteBuffer.wrap(blob, 10, 4).int, "the v1 iteration count field")
        ByteBuffer.wrap(blob).putInt(10, 600_001)
        Files.write(path, blob)
        assertFailsWith<AEADBadTagException> { Vault(path).read(pass.toCharArray()) }
    }

    @Test
    fun `an iteration count above the cap is refused before any key derivation`() {
        val (path, blob) = writtenV1()
        ByteBuffer.wrap(blob).putInt(10, 3_000_000)
        Files.write(path, blob)
        val e = assertFailsWith<IllegalStateException> { Vault(path).read(pass.toCharArray()) }
        assertContains(e.message.orEmpty(), "out of range")
    }

    @Test
    fun `the KDF id is bound as associated data`() {
        val (_, blob) = writtenV1()
        val aad = blob.copyOfRange(0, 42)
        assertContentEquals(VaultJson.toJson(data).toByteArray(Charsets.UTF_8), openV1With(blob, aad), "control: the untouched header opens")
        assertFailsWith<AEADBadTagException> { openV1With(blob, aad.copyOf().also { it[9] = 2 }) }
    }

    @Test
    fun `the version byte is bound as associated data`() {
        val (_, blob) = writtenV1()
        val aad = blob.copyOfRange(0, 42)
        assertContentEquals(VaultJson.toJson(data).toByteArray(Charsets.UTF_8), openV1With(blob, aad), "control: the untouched header opens")
        assertFailsWith<AEADBadTagException> { openV1With(blob, aad.copyOf().also { it[8] = 2 }) }
    }

    @Test
    fun `an unknown version is a typed refusal naming the version`() {
        val (path, blob) = writtenV1()
        blob[8] = 7
        Files.write(path, blob)
        val e = assertFailsWith<UnsupportedVaultVersionException> { Vault(path).read(pass.toCharArray()) }
        assertEquals(7, e.version)
        assertContains(e.message.orEmpty(), "version 7")
    }

    @Test
    fun `a truncated legacy vault is a clean refusal`() {
        val path = vaultPath()
        for (length in listOf(0, 7, 10, 43)) {
            Files.write(path, legacyBlob().copyOf(length))
            val e = assertFailsWith<IllegalStateException>("length $length") { Vault(path).read(pass.toCharArray()) }
            assertContains(e.message.orEmpty(), "too short")
        }
    }

    @Test
    fun `a truncated v1 vault is a clean refusal`() {
        val (path, blob) = writtenV1()
        for (length in listOf(8, 9, 14, 42, 57)) {
            Files.write(path, blob.copyOf(length))
            val e = assertFailsWith<IllegalStateException>("length $length") { Vault(path).read(pass.toCharArray()) }
            assertFalse(e is UnsupportedVaultVersionException, "length $length")
            assertContains(e.message.orEmpty(), "too short")
        }
    }
}
