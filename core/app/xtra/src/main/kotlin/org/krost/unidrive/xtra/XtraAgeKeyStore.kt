package org.krost.unidrive.xtra

import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import org.krost.unidrive.io.VaultEnvelope
import java.nio.file.Files
import java.nio.file.Path
import kage.crypto.x25519.X25519Identity

/**
 * The X25519 identity of the age-v1 content algorithm ([AgeV1Strategy], config `xtra_algorithm = "age-v1"`), one
 * per installation, beside the RSA key. Same versioned [VaultEnvelope] as the RSA key file and the credential
 * vault, under its own magic (`UD-XTAGE`): AES-256-GCM(identity), PBKDF2-HMAC-SHA256 with 600,000 iterations →
 * 256-bit key; a legacy file (salt ‖ iv ‖ ciphertext, no magic) is still read and rewritten by the next write. The
 * stored bytes are the identity's own `AGE-SECRET-KEY-1` encoding, so a load is one kage decode — and an export
 * is the decoded string, which the standard `age` tool accepts as-is.
 */
class XtraAgeKeyStore(
    private val keyPath: Path,
) {
    /** The key file's path, for messages that name it. */
    val path: Path
        get() = keyPath

    fun exists(): Boolean = Files.exists(keyPath)

    /**
     * A fresh identity under [passphrase]; never over an existing key file (it is every file's only key). The install is a
     * create-new ([createKeyFileExclusively]): of two generates racing for one path exactly one lands, and the other
     * throws [IllegalStateException] holding no key.
     */
    fun generate(passphrase: CharArray) {
        require(passphrase.size >= XtraKeyManager.MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} characters"
        }
        val identity = X25519Identity.Companion.new()
        writeKeyFile(passphrase, identity.encodeToString(), createNew = true)
    }

    /** Whether [passphrase] opens the key file (the unwrap succeeds). */
    fun opens(passphrase: CharArray): Boolean = runCatching { load(passphrase) }.isSuccess

    fun load(passphrase: CharArray): X25519Identity {
        val parsed = VaultEnvelope.XTRA_AGE.parse(Files.readAllBytes(keyPath))
        val encoded = String(VaultEnvelope.XTRA_AGE.open(parsed, VaultEnvelope.XTRA_AGE.key(passphrase, parsed)))
        return X25519Identity.Companion.decode(encoded)
    }

    /** The identity's own `AGE-SECRET-KEY-1` encoding: the string the standard `age` tool accepts as an identity file. */
    fun exportIdentity(passphrase: CharArray): String = load(passphrase).encodeToString()

    /**
     * Re-wraps the same identity under [newPassphrase]; the identity itself (what decrypts the content) is unchanged. The
     * load and the write are one step under the imports' lock (#1065): an import landing between them would be overwritten
     * by the identity it retired, with no copy kept.
     */
    fun changePassphrase(currentPassphrase: CharArray, newPassphrase: CharArray) {
        require(newPassphrase.size >= XtraKeyManager.MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} characters"
        }
        withKeyFileLock(keyPath) { writeKeyFile(newPassphrase, load(currentPassphrase).encodeToString()) }
    }

    /** The import's probe: decodes the string or throws, so a wrong file is refused before it can replace an identity. */
    fun probeIdentity(encoded: String) {
        X25519Identity.Companion.decode(encoded)
    }

    fun importIdentity(
        encoded: String,
        passphrase: CharArray,
        force: Boolean = false,
    ) {
        // Prove the import is an identity before it can replace one: the decode needs no passphrase (unlike the
        // RSA key's probe load), so it happens inside, where a wrong file fails with the identity untouched.
        X25519Identity.Companion.decode(encoded)
        // This path wraps a new envelope, so the floor applies here, and before the backup: a short passphrase
        // must leave the existing identity in place and write no .bak.
        require(passphrase.size >= XtraKeyManager.MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least ${XtraKeyManager.MIN_PASSPHRASE_LENGTH} characters"
        }
        // The check, the backup of a retired identity and the install are one step (withKeyFileLock), and into an
        // installation without an identity the install is a create-new: of two imports racing for it exactly one lands.
        withKeyFileLock(keyPath) {
            val replaced = exists()
            // The identity file is the only copy of what decrypts the account's content, so an import never silently
            // replaces one: a mistyped --input, or the other machine's older identity, would make every file this
            // installation already encrypted undecryptable.
            check(force || !replaced) { "An identity already exists at $keyPath; import with --force to replace it, after an export of it is safe" }
            if (replaced) {
                // A forced replace keeps the identity it retires beside the new one, so the files the old identity
                // encrypted stay decryptable after the import turns out to be the wrong one.
                retireKeyFile(keyPath)
            }
            writeKeyFile(passphrase, encoded, createNew = !replaced)
        }
    }

    private fun writeKeyFile(
        passphrase: CharArray,
        encodedIdentity: String,
        createNew: Boolean = false,
    ) {
        val sealed = VaultEnvelope.XTRA_AGE.seal(passphrase, encodedIdentity.toByteArray())
        val blob = sealed.blob
        Files.createDirectories(keyPath.parent)
        // archive#1053, the vault's rule: the key file is the only copy of what decrypts the account's content,
        // so the new bytes replace the old only once they decrypt back to what was written.
        val verify = { tmp: Path ->
            val onDisk = Files.readAllBytes(tmp)
            check(onDisk.contentEquals(blob)) { "The new key file is truncated; the old one was kept." }
            check(VaultEnvelope.XTRA_AGE.open(VaultEnvelope.XTRA_AGE.parse(onDisk), sealed.key).decodeToString() == encodedIdentity) {
                "The new key file is not what was written or does not decrypt; the old one was kept."
            }
        }
        if (createNew) createKeyFileExclusively(keyPath, blob, verify) else OwnerOnlyAtomicWrite.replace(keyPath, blob, verify = verify)
    }




}
