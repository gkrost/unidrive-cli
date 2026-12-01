package org.krost.unidrive.xtra

import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.streamingaead.AesGcmHkdfStreamingParameters
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import org.krost.unidrive.io.VaultEnvelope
import java.nio.file.Files
import java.nio.file.Path

/**
 * The Tink keyset of the tink-aes-gcm content strategy, one per installation, beside the other X-tra key
 * stores. Same versioned [VaultEnvelope] as every X-tra key file, under its own magic (`UD-XTTNK`): AES-256-GCM(keyset),
 * PBKDF2-HMAC-SHA256 with 600,000 iterations → 256-bit key (a legacy salt ‖ iv ‖ ciphertext file is still read), atomic owner-only write with verify-before-replace. The
 * stored bytes are Tink's serialized keyset (raw protobuf, ~131 bytes for the strategy's parameters) — Tink code
 * is required to read them, which is the strategy's documented tradeoff: no external recovery tool, unlike the
 * age-v1 identity that the standard `age` tool opens.
 */
class XtraTinkKeyStore(
    private val keyPath: Path,
) {
    /** The key file's path, for messages that name it. */
    val path: Path
        get() = keyPath

    fun exists(): Boolean = Files.exists(keyPath)

    // Never over an existing keyset: it is the only key material of every file it sealed, and a replacement
    // would turn each of them into a file sealed by another keyset. The install is a create-new
    // (createKeyFileExclusively): of two generates racing for one path exactly one lands.
    fun generate(passphrase: CharArray) {
        require(passphrase.size >= XtraKeyManager.MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} characters"
        }
        check(!exists()) { "X-tra Tink key file already exists, refusing to replace it: $keyPath" }
        val handle = KeysetHandle.generateNew(PARAMETERS, RegistryConfiguration.get())
        val serialized = TinkProtoKeysetFormat.serializeKeyset(handle, InsecureSecretKeyAccess.get(), RegistryConfiguration.get())
        try {
            writeKeyFile(passphrase, serialized, createNew = true)
        } finally {
            serialized.fill(0)
        }
    }

    /** Whether [passphrase] opens the key file (the unwrap succeeds). */
    fun opens(passphrase: CharArray): Boolean = runCatching { load(passphrase) }.isSuccess

    fun load(passphrase: CharArray): KeysetHandle {
        val parsed = VaultEnvelope.XTRA_TINK.parse(Files.readAllBytes(keyPath))
        val serialized = VaultEnvelope.XTRA_TINK.open(parsed, VaultEnvelope.XTRA_TINK.key(passphrase, parsed))
        try {
            return TinkProtoKeysetFormat.parseKeyset(serialized, InsecureSecretKeyAccess.get(), RegistryConfiguration.get())
        } finally {
            serialized.fill(0)
        }
    }

    /**
     * Re-wraps the same keyset under [newPassphrase]; the keyset itself (what decrypts the content) is unchanged. All
     * X-tra key files share one passphrase, so a rotation re-wraps each of them — this is the Tink file's share. The load
     * and the write are one step under the imports' lock (#1065), so a keyset installed in between is not overwritten.
     */
    fun changePassphrase(
        currentPassphrase: CharArray,
        newPassphrase: CharArray,
    ) {
        require(newPassphrase.size >= XtraKeyManager.MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} characters"
        }
        withKeyFileLock(keyPath) {
            val serialized = TinkProtoKeysetFormat.serializeKeyset(load(currentPassphrase), InsecureSecretKeyAccess.get(), RegistryConfiguration.get())
            try {
                writeKeyFile(newPassphrase, serialized)
            } finally {
                serialized.fill(0)
            }
        }
    }

    private fun writeKeyFile(
        passphrase: CharArray,
        serializedKeyset: ByteArray,
        createNew: Boolean = false,
    ) {
        val sealed = VaultEnvelope.XTRA_TINK.seal(passphrase, serializedKeyset)
        val blob = sealed.blob
        Files.createDirectories(keyPath.parent)
        // archive#1053, the vault's rule: the key file is the only copy of what decrypts the account's content,
        // so the new bytes replace the old only once they decrypt back to what was written.
        val verify = { tmp: Path ->
            val onDisk = Files.readAllBytes(tmp)
            check(onDisk.contentEquals(blob)) { "The new key file is truncated; the old one was kept." }
            val verified = VaultEnvelope.XTRA_TINK.open(VaultEnvelope.XTRA_TINK.parse(onDisk), sealed.key)
            try {
                check(verified.contentEquals(serializedKeyset)) {
                    "The new key file is not what was written or does not decrypt; the old one was kept."
                }
            } finally {
                verified.fill(0)
            }
        }
        if (createNew) createKeyFileExclusively(keyPath, blob, verify) else OwnerOnlyAtomicWrite.replace(keyPath, blob, verify = verify)
    }

    companion object {
        // Tink resolves keyset parameters and primitives through its registry. Registering when the class loads
        // (not in generate) is what lets a later process — the daemon after setup — load, list and decrypt.
        init {
            StreamingAeadConfig.register()
        }

        /** 256-bit content keys, SHA-256 HKDF, 64 KiB ciphertext segments — the strategy's size math assumes these. */
        val PARAMETERS: AesGcmHkdfStreamingParameters = AesGcmHkdfStreamingParameters.builder()
            .setKeySizeBytes(32)
            .setDerivedAesGcmKeySizeBytes(32)
            .setHkdfHashType(AesGcmHkdfStreamingParameters.HashType.SHA256)
            .setCiphertextSegmentSizeBytes(64 * 1024)
            .build()
    }
}
