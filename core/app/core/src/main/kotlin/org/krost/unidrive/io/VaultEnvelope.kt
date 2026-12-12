package org.krost.unidrive.io

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.krost.unidrive.FrozenNames

/**
 * A vault.enc or X-tra key file of a format version this build does not read (a newer Universal Drive wrote it). An
 * IllegalStateException, so every caller answers it as a damaged file, never as a wrong passphrase.
 */
class UnsupportedVaultVersionException(
    val version: Int,
    label: String = "Vault file",
) : IllegalStateException("$label has format version $version, which this version of Universal Drive cannot read.")

/**
 * The on-disk envelope of vault.enc and of the three X-tra key files; each file kind has its own 8-byte magic
 * ([VAULT], [XTRA_RSA], [XTRA_AGE], [XTRA_TINK]), bound as associated data, so one kind cannot be swapped for another.
 *
 * v1: `magic (8) || version (1) = 1 || KDF id (1) = 1, PBKDF2-HMAC-SHA256 || iterations (4, big-endian)
 * || salt (16) || iv (12) || ciphertext+GCM-tag`. Everything before the ciphertext is the GCM associated data, so a
 * changed version, KDF id or parameter fails the tag.
 *
 * Legacy (no magic): `salt (16) || iv (12) || ciphertext+GCM-tag`, PBKDF2-HMAC-SHA256 at 600,000 iterations, no
 * associated data. It is still read; every write is v1, so the next write after a read rewrites it.
 */
class VaultEnvelope private constructor(
    magicText: String,
    private val label: String,
) {
    private val magic = magicText.toByteArray(Charsets.US_ASCII)

    companion object {
        const val VERSION = 1
        const val KDF_PBKDF2_SHA256 = 1
        const val ITERATIONS = 600_000
        const val MAX_ITERATIONS = 2_000_000
        private const val SALT_LENGTH = 16
        private const val IV_LENGTH = 12
        private const val KEY_LENGTH_BITS = 256
        private const val GCM_TAG_BITS = 128
        private const val TAG_LENGTH = GCM_TAG_BITS / 8
        private const val V1_HEADER_LENGTH = 8 + 1 + 1 + 4 + SALT_LENGTH + IV_LENGTH

        private val KIND_LABELS =
            mapOf(
                FrozenNames.VAULT_MAGIC to "Vault file",
                FrozenNames.XTRA_RSA_KEY_MAGIC to "X-tra key file",
                FrozenNames.XTRA_AGE_KEY_MAGIC to "X-tra age key file",
                FrozenNames.XTRA_TINK_KEY_MAGIC to "X-tra Tink key file",
            )

        val VAULT = of(FrozenNames.VAULT_MAGIC)
        val XTRA_RSA = of(FrozenNames.XTRA_RSA_KEY_MAGIC)
        val XTRA_AGE = of(FrozenNames.XTRA_AGE_KEY_MAGIC)
        val XTRA_TINK = of(FrozenNames.XTRA_TINK_KEY_MAGIC)

        private fun of(magic: String) = VaultEnvelope(magic, KIND_LABELS.getValue(magic))
    }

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
            ByteBuffer.allocate(V1_HEADER_LENGTH).put(magic).put(VERSION.toByte()).put(KDF_PBKDF2_SHA256.toByte())
                .putInt(ITERATIONS).put(salt).put(iv).array()
        val key = deriveKey(passphrase, salt, ITERATIONS)
        return Sealed(aad + gcm(Cipher.ENCRYPT_MODE, key, iv, aad).doFinal(plaintext), key)
    }

    /** Splits [blob]; a file too short for its format is an IllegalStateException. */
    fun parse(blob: ByteArray): Parsed {
        if (blob.size < magic.size || !blob.copyOfRange(0, magic.size).contentEquals(magic)) {
            refuseOtherKind(blob)
            return parseLegacy(blob)
        }
        check(blob.size > magic.size) { "$label is corrupted or too short." }
        val version = blob[magic.size].toInt() and 0xFF
        if (version != VERSION) throw UnsupportedVaultVersionException(version, label)
        check(blob.size >= V1_HEADER_LENGTH + TAG_LENGTH) { "$label is corrupted or too short." }
        val kdf = blob[magic.size + 1].toInt() and 0xFF
        check(kdf == KDF_PBKDF2_SHA256) { "$label names an unknown key derivation (id $kdf)." }
        val iterations = ByteBuffer.wrap(blob, magic.size + 2, 4).int
        check(iterations in ITERATIONS..MAX_ITERATIONS) { "$label names an iteration count out of range." }
        val saltAt = magic.size + 6
        return Parsed(
            salt = blob.copyOfRange(saltAt, saltAt + SALT_LENGTH),
            iv = blob.copyOfRange(saltAt + SALT_LENGTH, V1_HEADER_LENGTH),
            iterations = iterations,
            aad = blob.copyOfRange(0, V1_HEADER_LENGTH),
            body = blob.copyOfRange(V1_HEADER_LENGTH, blob.size),
        )
    }

    // A file of another kind is named, not tried as legacy bytes: the legacy format has no magic to tell it apart.
    private fun refuseOtherKind(blob: ByteArray) {
        if (blob.size < magic.size) return
        val other = KIND_LABELS[String(blob, 0, magic.size, Charsets.US_ASCII)] ?: return
        error("This file is a $other, not a $label.")
    }

    private fun parseLegacy(blob: ByteArray): Parsed {
        check(blob.size >= SALT_LENGTH + IV_LENGTH + TAG_LENGTH) { "$label is corrupted or too short." }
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
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(raw, "AES").also { raw.fill(0) }
        } finally {
            spec.clearPassword()
        }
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
