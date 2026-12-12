package org.krost.unidrive.sync

import org.krost.unidrive.FrozenNames
import org.krost.unidrive.io.OwnerOnly
import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import org.krost.unidrive.io.VaultEnvelope
import org.krost.unidrive.io.createOwnerOnlyFile
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import javax.crypto.SecretKey

private val vaultLog = LoggerFactory.getLogger("org.krost.unidrive.sync.Vault")

/**
 * What a vault write that did not throw means. A write that fails before the replace throws and the old vault (and
 * its passphrase) stands. [CommittedMarkerStale] is the other half: the new vault is installed, only the new
 * passphrase opens it, and the sealing marker of a sealing-off vault could not be removed (it over-locks until the
 * next read repairs it) — a passphrase rotation must report that as a commit with a warning, not as a failure.
 */
sealed interface VaultWriteOutcome {
    data object Committed : VaultWriteOutcome

    class CommittedMarkerStale(val cause: IOException) : VaultWriteOutcome
}

/**
 * Encrypted credential vault backed by AES-256-GCM.
 *
 * Binary file format: the versioned envelope of [VaultEnvelope] (#1043); a file without its magic is the legacy
 * `salt (16 bytes) || iv (12 bytes) || ciphertext+GCM-tag`, still read and rewritten as v1 at the next write.
 *
 * Key derivation: PBKDF2-HMAC-SHA256, 600,000 iterations, 16-byte salt → 256-bit key.
 */
class Vault(
    private val vaultPath: Path,
    // Test seam: runs after the new vault is written and synced to its temp file, before it is checked and moved over
    // the old one. A test makes it throw (a crash, a full disk) or damage the file; production never sets it.
    private val beforeCommit: (Path) -> Unit = {},
) {
    companion object {
        const val MIN_PASSPHRASE_LENGTH = 8

        /** The reserved entry that holds the X-tra passphrase (issue#796); `.` is not valid in a profile name. */
        const val XTRA_ENTRY = ".xtra"

        /** The suffix of the marker file beside the vault that says the vault carries [XTRA_ENTRY]. */
        private const val XTRA_MARKER_SUFFIX = ".xtra"
        private const val SEALING_MARKER_SUFFIX = ".sealing"
        private const val SEAL_SECTION = FrozenNames.CREDENTIAL_SEAL_VAULT_SECTION
        private val processLock = Any()

        /** Known credential field names that should be vaulted. */
        val SENSITIVE_FIELDS =
            setOf(
                "access_key_id",
                "secret_access_key",
                "password",
                "client_id",
                "client_secret",
            )
    }

    fun exists(): Boolean = Files.exists(vaultPath)

    /**
     * The marker beside the vault (`vault.enc.xtra`, empty, not a secret): present exactly while the vault was last
     * written or read holding [XTRA_ENTRY]. A locked daemon cannot read the vault, so the marker is how it knows
     * before the unlock whether the vault is the X-tra passphrase's way in (issue#796).
     */
    val xtraMarker: Path get() = vaultPath.resolveSibling(vaultPath.fileName.toString() + XTRA_MARKER_SUFFIX)

    val carriesXtra: Boolean get() = Files.exists(xtraMarker)

    // Best effort: the marker only steers the locked start, so a read-only directory must not fail a read or a write.
    private fun syncXtraMarker(data: Map<String, Map<String, String>>) {
        runCatching {
            if (XTRA_ENTRY in data) {
                if (!Files.exists(xtraMarker)) createOwnerOnlyFile(xtraMarker)
            } else {
                Files.deleteIfExists(xtraMarker)
            }
        }.onFailure { vaultLog.warn("X-tra marker {} not kept in step with the vault: {}", xtraMarker, it.toString()) }
    }

    /** The marker beside the vault (`vault.enc.sealing`, empty): present exactly while the vault's seal section says `enabled = true`. */
    val sealingMarker: Path get() = vaultPath.resolveSibling(vaultPath.fileName.toString() + SEALING_MARKER_SUFFIX)

    /** Whether sealing is on, known without opening the vault; false when the marker cannot be checked. */
    val sealingMarked: Boolean get() = runCatching { Files.exists(sealingMarker) }.getOrDefault(false)

    // Whether [data]'s seal section switches sealing on.
    private fun sealingWanted(data: Map<String, Map<String, String>>): Boolean =
        data[SEAL_SECTION]?.get("enabled") == "true"

    // Best effort like the X-tra marker: a marker that cannot be kept never fails a read. The write path keeps
    // the marker in step itself, direction-dependent and checked (see [write]).
    private fun syncSealingMarker(data: Map<String, Map<String, String>>) {
        runCatching {
            if (sealingWanted(data)) {
                if (!Files.exists(sealingMarker)) createOwnerOnlyFile(sealingMarker)
            } else {
                Files.deleteIfExists(sealingMarker)
            }
        }.onFailure { vaultLog.warn("Sealing marker {} not kept in step with the vault: {}", sealingMarker, it.toString()) }
    }

    fun init(passphrase: CharArray) {
        requireMinLength(passphrase)
        write(passphrase, emptyMap())
    }

    fun read(passphrase: CharArray): Map<String, Map<String, String>> = read(passphrase) {}

    internal fun read(
        passphrase: CharArray,
        beforeMarkerRepair: () -> Unit,
    ): Map<String, Map<String, String>> {
        val blob = Files.readAllBytes(vaultPath)
        val parsed = VaultEnvelope.VAULT.parse(blob)
        val plaintext = VaultEnvelope.VAULT.open(parsed, VaultEnvelope.VAULT.key(passphrase, parsed))
        val data = VaultJson.parseJson(String(plaintext, Charsets.UTF_8))
        beforeMarkerRepair()
        // Repair only the generation we decrypted. Vault replacement and deletion hold the same file lock.
        runCatching {
            withCommitLock {
                if (Files.readAllBytes(vaultPath).contentEquals(blob)) {
                    syncXtraMarker(data)
                    syncSealingMarker(data)
                }
            }
        }
        return data
    }

    fun write(
        passphrase: CharArray,
        data: Map<String, Map<String, String>>,
    ) {
        (writeReporting(passphrase, data) as? VaultWriteOutcome.CommittedMarkerStale)?.let { throw it.cause }
    }

    /**
     * [write] that tells a committed write whose stale-marker cleanup failed apart from a failed one: the former
     * returns [VaultWriteOutcome.CommittedMarkerStale] (the new vault is installed), the latter throws.
     */
    fun writeReporting(
        passphrase: CharArray,
        data: Map<String, Map<String, String>>,
    ): VaultWriteOutcome {
        requireMinLength(passphrase)
        val json = VaultJson.toJson(data)
        val sealed = VaultEnvelope.VAULT.seal(passphrase, json.toByteArray(Charsets.UTF_8))

        Files.createDirectories(vaultPath.parent)
        // archive#1053: the vault is the only copy of what `vault encrypt` takes out of config.toml and of what `change-passphrase`
        // re-encrypts, so it is never truncated in place: the new bytes replace the old vault only once they decrypt.
        val blob = sealed.blob
        var outcome: VaultWriteOutcome = VaultWriteOutcome.Committed
        withCommitLock {
            // The sealing marker moves in the direction that cannot under-protect (#1326, review): a marker the
            // vault is about to need is created BEFORE the replace, so its failure refuses the write and the old
            // vault stays as it was; a marker the vault no longer wants is removed only AFTER the replace
            // succeeded, so a crash in between leaves the vault and its marker sealing-on together — never an
            // enabled vault beside no marker, which would let a later locked start miss that sealing is on and
            // write credentials platform-only. A removal that still fails after the replace is reported as
            // [VaultWriteOutcome.CommittedMarkerStale]: the new vault stands, the stale marker over-locks, and the
            // next read repairs it. The X-tra marker stays best effort
            // everywhere (it only steers the locked start).
            if (sealingWanted(data) && !Files.exists(sealingMarker)) createOwnerOnlyFile(sealingMarker)
            OwnerOnlyAtomicWrite.replace(vaultPath, blob, beforeCommit = beforeCommit) { tmp ->
                if (!isIntactVault(tmp, blob, sealed.key, json.toByteArray(Charsets.UTF_8))) {
                    throw IOException("The new vault is not what was written or does not decrypt; the old one was kept.")
                }
            }
            if (!sealingWanted(data)) {
                try {
                    Files.deleteIfExists(sealingMarker)
                } catch (e: IOException) {
                    outcome = VaultWriteOutcome.CommittedMarkerStale(e)
                }
            }
            syncXtraMarker(data)
        }
        return outcome
    }

    fun delete() {
        if (Files.notExists(vaultPath.toAbsolutePath().parent)) return
        withCommitLock {
            Files.deleteIfExists(vaultPath)
            runCatching { Files.deleteIfExists(xtraMarker) }
            runCatching { Files.deleteIfExists(sealingMarker) }
        }
    }

    // Keep the lock file across writes and deletes so processes always lock the same inode.
    private fun withCommitLock(action: () -> Unit) = synchronized(processLock) {
        val lockPath = vaultPath.resolveSibling("${vaultPath.fileName}.lock")
        val options = setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        val channel = if ("posix" in lockPath.fileSystem.supportedFileAttributeViews()) {
            val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            FileChannel.open(lockPath, options, ownerOnly)
        } else {
            FileChannel.open(lockPath, options)
        }
        channel.use {
            OwnerOnly.requireFile(lockPath)
            it.lock().use { action() }
        }
    }

    // True when [file] holds exactly [blob] (header, salt and iv included) and it decrypts, under [key], to [expected]: what a
    // vault must do before it replaces the old one.
    private fun isIntactVault(
        file: Path,
        blob: ByteArray,
        key: SecretKey,
        expected: ByteArray,
    ): Boolean {
        val onDisk = Files.readAllBytes(file)
        if (!onDisk.contentEquals(blob)) return false
        return try {
            VaultEnvelope.VAULT.open(VaultEnvelope.VAULT.parse(onDisk), key).contentEquals(expected)
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    private fun requireMinLength(passphrase: CharArray) {
        require(passphrase.size >= MIN_PASSPHRASE_LENGTH) {
            "Passphrase must be at least $MIN_PASSPHRASE_LENGTH characters."
        }
    }
}
