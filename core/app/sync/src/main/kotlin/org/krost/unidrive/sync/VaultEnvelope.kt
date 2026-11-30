package org.krost.unidrive.sync

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * #1043: a vault.enc of a format version this build does not read (a newer unidrive wrote it). It is an
 * IllegalStateException so every caller answers it as it answers a damaged vault, never as a wrong passphrase.
 */
class UnsupportedVaultVersionException(
    val version: Int,
) : IllegalStateException("Vault file has format version $version, which this unidrive cannot read.")

/**
 * The on-disk envelope of vault.enc (#1043).
 *
 * v1: `magic "UD-VAULT" (8) || version (1) = 1 || KDF id (1) = 1, PBKDF2-HMAC-SHA256 || iterations (4, big-endian)
 * || salt (16) || iv (12) || ciphertext+GCM-tag`. Everything before the ciphertext is the GCM associated data, so a
 * changed version, KDF id or parameter fails the tag.
 *
 * Legacy (no magic): `salt (16) || iv (12) || ciphertext+GCM-tag`, PBKDF2-HMAC-SHA256 at 600,000 iterations, no
 * associated data. It is still read; every write is v1, so the next write after a read rewrites it.
 */
internal object VaultEnvelope {
    private val MAGIC = "UD-VAULT".toByteArray(Charsets.US_ASCII)
    const val VERSION = 1
    const val KDF_PBKDF2_SHA256 = 1
    const val ITERATIONS = 600_000
    private const val MAX_ITERATIONS = 10_000_000
    private const val SALT_LENGTH = 16
    private const val IV_LENGTH = 12
    private const val KEY_LENGTH_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val TAG_LENGTH = GCM_TAG_BITS / 8
    private const val V1_HEADER_LENGTH = 8 + 1 + 1 + 4 + SALT_LENGTH + IV_LENGTH

    /** A parsed vault file: [aad] is empty for the legacy format. */
    class Parsed(
        val salt: ByteArray,
        val iv: ByteArray,
        val iterations: Int,
        val aad: ByteArray,
        val body: ByteArray,
    )

    /** A freshly sealed v1 file and the key it was sealed under (so the write can check it without a second KDF run). */
    class Sealed(
        val blob: ByteArray,
        val key: SecretKey,
    )

    fun seal(
        passphrase: CharArray,
        plaintext: ByteArray,
    ): Sealed {
        val salt = randomBytes(SALT_LENGTH)
        val iv = randomBytes(IV_LENGTH)
        val aad =
            ByteBuffer.allocate(V1_HEADER_LENGTH).put(MAGIC).put(VERSION.toByte()).put(KDF_PBKDF2_SHA256.toByte())
                .putInt(ITERATIONS).put(salt).put(iv).array()
        val key = deriveKey(passphrase, salt, ITERATIONS)
        return Sealed(aad + gcm(Cipher.ENCRYPT_MODE, key, iv, aad).doFinal(plaintext), key)
    }

    /** Splits [blob]; a file too short for its format is an IllegalStateException (#1096), as before the envelope. */
    fun parse(blob: ByteArray): Parsed {
        if (blob.size < MAGIC.size || !blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return parseLegacy(blob)
        check(blob.size > MAGIC.size) { "Vault file is corrupted or too short." }
        val version = blob[MAGIC.size].toInt() and 0xFF
        if (version != VERSION) throw UnsupportedVaultVersionException(version)
        check(blob.size >= V1_HEADER_LENGTH + TAG_LENGTH) { "Vault file is corrupted or too short." }
        val kdf = blob[MAGIC.size + 1].toInt() and 0xFF
        check(kdf == KDF_PBKDF2_SHA256) { "Vault file names an unknown key derivation (id $kdf)." }
        val iterations = ByteBuffer.wrap(blob, MAGIC.size + 2, 4).int
        check(iterations in ITERATIONS..MAX_ITERATIONS) { "Vault file names an iteration count out of range." }
        val saltAt = MAGIC.size + 6
        return Parsed(
            salt = blob.copyOfRange(saltAt, saltAt + SALT_LENGTH),
            iv = blob.copyOfRange(saltAt + SALT_LENGTH, V1_HEADER_LENGTH),
            iterations = iterations,
            aad = blob.copyOfRange(0, V1_HEADER_LENGTH),
            body = blob.copyOfRange(V1_HEADER_LENGTH, blob.size),
        )
    }

    private fun parseLegacy(blob: ByteArray): Parsed {
        check(blob.size >= SALT_LENGTH + IV_LENGTH + TAG_LENGTH) { "Vault file is corrupted or too short." }
        return Parsed(
            salt = blob.copyOfRange(0, SALT_LENGTH),
            iv = blob.copyOfRange(SALT_LENGTH, SALT_LENGTH + IV_LENGTH),
            iterations = ITERATIONS,
            aad = ByteArray(0),
            body = blob.copyOfRange(SALT_LENGTH + IV_LENGTH, blob.size),
        )
    }

    fun key(
        passphrase: CharArray,
        parsed: Parsed,
    ): SecretKey = deriveKey(passphrase, parsed.salt, parsed.iterations)

    fun open(
        parsed: Parsed,
        key: SecretKey,
    ): ByteArray = gcm(Cipher.DECRYPT_MODE, key, parsed.iv, parsed.aad).doFinal(parsed.body)

    private fun deriveKey(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int,
    ): SecretKey {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_LENGTH_BITS)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    private fun gcm(
        mode: Int,
        key: SecretKey,
        iv: ByteArray,
        aad: ByteArray,
    ): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            if (aad.isNotEmpty()) updateAAD(aad)
        }

    private fun randomBytes(length: Int): ByteArray = ByteArray(length).also { SecureRandom().nextBytes(it) }
}
