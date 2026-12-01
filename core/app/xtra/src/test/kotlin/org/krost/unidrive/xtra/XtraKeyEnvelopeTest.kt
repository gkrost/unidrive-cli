package org.krost.unidrive.xtra

import org.krost.unidrive.io.UnsupportedVaultVersionException
import org.krost.unidrive.sync.Vault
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
 * #1043 slice 2: xtra.key, xtra-age.key and xtra-tink.key carry the versioned envelope vault.enc has (magic, version,
 * KDF id and iteration count as GCM associated data); a file without the magic is the legacy `salt || iv || ct` and
 * still opens. One test per invariant, each run over all three file kinds. The legacy files and the tag checks are
 * built here from the format alone, independently of the production envelope.
 */
class XtraKeyEnvelopeTest {
    private val pass = "envelope-pass-123".toCharArray()
    private val otherPass = "another-pass-456".toCharArray()

    private class Kind(
        val name: String,
        val magic: String,
        val generate: (Path, CharArray) -> Unit,
        val load: (Path, CharArray) -> Unit,
        val rewrite: (Path, CharArray, CharArray) -> Unit,
    )

    private val kinds =
        listOf(
            Kind(
                "xtra.key",
                "UD-XTRSA",
                { p, pw -> XtraKeyManager(p).generate(pw) },
                { p, pw -> XtraKeyManager(p).load(pw) },
                { p, old, new -> XtraKeyManager(p).also { it.load(old) }.changePassphrase(new) },
            ),
            Kind(
                "xtra-age.key",
                "UD-XTAGE",
                { p, pw -> XtraAgeKeyStore(p).generate(pw) },
                { p, pw -> XtraAgeKeyStore(p).load(pw) },
                { p, old, new -> XtraAgeKeyStore(p).changePassphrase(old, new) },
            ),
            Kind(
                "xtra-tink.key",
                "UD-XTTNK",
                { p, pw -> XtraTinkKeyStore(p).generate(pw) },
                { p, pw -> XtraTinkKeyStore(p).load(pw) },
                { p, old, new -> XtraTinkKeyStore(p).changePassphrase(old, new) },
            ),
        )

    private fun path(kind: Kind): Path = TestScratch.directory("xtra-envelope-${kind.magic}").resolve(kind.name)

    private fun written(kind: Kind): Pair<Path, ByteArray> {
        val p = path(kind)
        kind.generate(p, pass)
        return p to Files.readAllBytes(p)
    }

    private fun pbkdf2(
        salt: ByteArray,
        iterations: Int,
    ) = SecretKeySpec(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pass, salt, iterations, 256)).encoded,
        "AES",
    )

    private fun gcm(
        mode: Int,
        salt: ByteArray,
        iterations: Int,
        iv: ByteArray,
        aad: ByteArray,
    ) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, pbkdf2(salt, iterations), GCMParameterSpec(128, iv))
        if (aad.isNotEmpty()) updateAAD(aad)
    }

    // v1 layout: magic (8) | version | kdf | iterations (4) | salt (16) at 14 | iv (12) at 30 | ciphertext at 42.
    private fun openV1With(
        blob: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val iterations = ByteBuffer.wrap(blob, 10, 4).int
        return gcm(Cipher.DECRYPT_MODE, blob.copyOfRange(14, 30), iterations, blob.copyOfRange(30, 42), aad)
            .doFinal(blob, 42, blob.size - 42)
    }

    // The format every unidrive before #1043 wrote: salt (16) || iv (12) || ciphertext+tag, no associated data.
    private fun legacyOf(v1: ByteArray): ByteArray {
        val plaintext = openV1With(v1, v1.copyOfRange(0, 42))
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        return salt + iv + gcm(Cipher.ENCRYPT_MODE, salt, 600_000, iv, ByteArray(0)).doFinal(plaintext)
    }

    @Test
    fun `a legacy key file without the magic still loads`() {
        for (kind in kinds) {
            val (p, v1) = written(kind)
            Files.write(p, legacyOf(v1))
            kind.load(p, pass)
        }
    }

    @Test
    fun `the next write rewrites a legacy key file as v1 and it loads under the new passphrase`() {
        for (kind in kinds) {
            val (p, v1) = written(kind)
            val legacy = legacyOf(v1)
            Files.write(p, legacy)
            kind.rewrite(p, pass, otherPass)
            val blob = Files.readAllBytes(p)
            assertContentEquals(kind.magic.toByteArray(Charsets.US_ASCII), blob.copyOfRange(0, 8), "${kind.name} magic")
            assertFalse(blob.contentEquals(legacy), "${kind.name} rewritten")
            kind.load(p, otherPass)
        }
    }

    @Test
    fun `a written key file has the envelope - magic, version, KDF id and iteration count`() {
        for (kind in kinds) {
            val (p, blob) = written(kind)
            assertContentEquals(kind.magic.toByteArray(Charsets.US_ASCII), blob.copyOfRange(0, 8), "${kind.name} magic")
            assertEquals(1, blob[8].toInt(), "${kind.name} version")
            assertEquals(1, blob[9].toInt(), "${kind.name} KDF id: PBKDF2-HMAC-SHA256")
            assertEquals(600_000, ByteBuffer.wrap(blob, 10, 4).int, "${kind.name} iterations")
            kind.load(p, pass)
        }
    }

    @Test
    fun `a tampered iteration count fails authentication`() {
        for (kind in kinds) {
            val (p, blob) = written(kind)
            ByteBuffer.wrap(blob).putInt(10, 600_001)
            Files.write(p, blob)
            assertFailsWith<AEADBadTagException>(kind.name) { kind.load(p, pass) }
        }
    }

    @Test
    fun `the version byte is bound as associated data`() {
        for (kind in kinds) {
            val (_, blob) = written(kind)
            val aad = blob.copyOfRange(0, 42)
            openV1With(blob, aad)
            assertFailsWith<AEADBadTagException>(kind.name) { openV1With(blob, aad.copyOf().also { it[8] = 2 }) }
        }
    }

    @Test
    fun `the KDF id is bound as associated data`() {
        for (kind in kinds) {
            val (_, blob) = written(kind)
            val aad = blob.copyOfRange(0, 42)
            openV1With(blob, aad)
            assertFailsWith<AEADBadTagException>(kind.name) { openV1With(blob, aad.copyOf().also { it[9] = 2 }) }
        }
    }

    @Test
    fun `an unknown version is a typed refusal naming the version`() {
        for (kind in kinds) {
            val (p, blob) = written(kind)
            blob[8] = 7
            Files.write(p, blob)
            val e = assertFailsWith<UnsupportedVaultVersionException>(kind.name) { kind.load(p, pass) }
            assertEquals(7, e.version)
            assertContains(e.message.orEmpty(), "version 7")
            assertContains(e.message.orEmpty(), "X-tra")
        }
    }

    @Test
    fun `a key file of one kind presented as another is refused by name`() {
        for (from in kinds) {
            val (_, blob) = written(from)
            for (to in kinds.filter { it !== from }) {
                val p = path(to)
                Files.write(p, blob)
                val e = assertFailsWith<IllegalStateException>("${from.name} as ${to.name}") { to.load(p, pass) }
                assertContains(e.message.orEmpty(), "not a")
            }
        }
    }

    @Test
    fun `a key file presented as a vault file is refused by name`() {
        for (kind in kinds) {
            val (_, blob) = written(kind)
            val vaultFile = TestScratch.directory("xtra-envelope-as-vault").resolve("vault.enc")
            Files.write(vaultFile, blob)
            val e = assertFailsWith<IllegalStateException>(kind.name) { Vault(vaultFile).read(pass) }
            assertContains(e.message.orEmpty(), "X-tra")
            assertContains(e.message.orEmpty(), "not a Vault file")
        }
    }

    @Test
    fun `a vault file presented as a key file is refused by name`() {
        val vaultFile = TestScratch.directory("xtra-envelope-vault").resolve("vault.enc")
        Vault(vaultFile).write(pass, emptyMap())
        for (kind in kinds) {
            val p = path(kind)
            Files.copy(vaultFile, p, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            val e = assertFailsWith<IllegalStateException>(kind.name) { kind.load(p, pass) }
            assertContains(e.message.orEmpty(), "Vault file")
        }
    }

    @Test
    fun `the magic is bound as associated data, so a relabelled key file fails the tag`() {
        for (from in kinds) {
            val (_, blob) = written(from)
            val to = kinds.first { it !== from }
            val aad = blob.copyOfRange(0, 42)
            openV1With(blob, aad)
            val relabelled = aad.copyOf().also { to.magic.toByteArray(Charsets.US_ASCII).copyInto(it) }
            assertFailsWith<AEADBadTagException>(from.name) { openV1With(blob, relabelled) }
        }
    }

    @Test
    fun `the iteration bounds apply - above the cap and below the floor are refused before key derivation`() {
        for (kind in kinds) {
            val (p, blob) = written(kind)
            for (bad in listOf(3_000_000, 599_999, 0, -1)) {
                ByteBuffer.wrap(blob).putInt(10, bad)
                Files.write(p, blob)
                val e = assertFailsWith<IllegalStateException>("${kind.name} $bad") { kind.load(p, pass) }
                assertContains(e.message.orEmpty(), "out of range")
            }
        }
    }

    @Test
    fun `a truncated key file is a clean refusal, not a version error`() {
        for (kind in kinds) {
            val (p, blob) = written(kind)
            for (length in listOf(0, 7, 8, 9, 14, 42, 57)) {
                Files.write(p, blob.copyOf(length))
                val e = assertFailsWith<IllegalStateException>("${kind.name} $length") { kind.load(p, pass) }
                assertFalse(e is UnsupportedVaultVersionException, "${kind.name} $length")
                assertContains(e.message.orEmpty(), "too short")
            }
        }
    }
}
