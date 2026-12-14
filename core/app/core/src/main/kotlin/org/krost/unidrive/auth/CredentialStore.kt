package org.krost.unidrive.auth

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.krost.unidrive.io.OwnerOnly
import org.krost.unidrive.io.withLocalIoRetryBlocking
import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Shared credential-file load, save and delete with an atomic write, so a crash mid-write never leaves a
 * corrupted credential file. Construction is configuration only; no I/O happens until [load], [save] or [delete].
 * The optional [validate] hook rejects a parseable but obviously bad value (e.g. an empty access token).
 */
public class CredentialStore<T>(
    private val dir: Path,
    private val fileName: String,
    private val serializer: KSerializer<T>,
    private val validate: (T) -> Boolean = { true },
    private val protector: CredentialProtector? = null,
) {
    private val log = org.slf4j.LoggerFactory.getLogger(CredentialStore::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    private val file: Path get() = dir.resolve(fileName)
    private val superseded = SupersededReferences(dir, fileName)

    // Test seam: a file that vanishes between the exists() check and the read throws java.nio's NoSuchFileException,
    // which a test cannot provoke deterministically otherwise.
    internal var readFile: (Path) -> String = { Files.readString(it) }

    /**
     * Loads and parses the credential file. Returns `null` only for a missing file, corrupt content (logged, so
     * the caller re-authenticates) and a failed [validate]. Every other failure throws rather than reading as
     * "signed out": a [CredentialProtectionException] and any I/O failure on a file that exists (a lock that
     * outlasts the one retry, a permission error).
     */
    public fun load(): T? = load(migrate = true)

    /**
     * Like [load], with the legacy-plaintext migration optional. `migrate = false` decodes and validates
     * **without writing**, for a read-only diagnostic tool that must not rewrite the file or change its permissions.
     */
    public fun load(migrate: Boolean): T? {
        if (!Files.exists(file)) return null
        if (migrate && protector != null && superseded.pending().isNotEmpty()) settleSuperseded(protector, null)

        return try {
            // A file locked by an antivirus or backup tool is an I/O failure, not "not signed in": reading it as
            // null sent the daemon into a needless re-sign-in. One retry through the lock window, then it propagates.
            val raw = withLocalIoRetryBlocking { readFile(file) }
            requireSealReadable(raw)
            val decoded = protector?.let { decodeWithAnyId(it, raw) }
            if (migrate && decoded != null && !decoded.protected) {
                // Protect even malformed legacy content before parsing it, so migration does not depend on valid
                // JSON. The decoded text, not the raw file: a re-seal rewrites a value protected by another layer.
                upgradeOrKeepPlain(raw, decoded.plaintext)
            }
            val parsed = json.decodeFromString(serializer, decoded?.plaintext ?: raw)
            if (!validate(parsed)) {
                log.warn(
                    "Credential file at {} failed the validate() guard — discarding so caller refreshes",
                    file,
                )
                return null
            }
            parsed
        } catch (e: CredentialProtectionException) {
            throw e
        } catch (e: kotlinx.serialization.SerializationException) {
            // A decode error's message quotes the JSON it choked on, which here is the secret; name the shape instead.
            log.warn(
                "Credential file at {} is not readable ({}); discarding so the caller refreshes",
                file,
                describeDecodeError(e),
            )
            null
        } catch (e: NoSuchFileException) {
            log.warn("Credential file at {} vanished while it was read; treating as signed out", file, e)
            null
        } catch (e: Exception) {
            log.warn("Failed to load credentials from {}: {}", file, e.message)
            throw e
        }
    }

    /**
     * #1412: a plain file whose protection upgrade the backend refuses (a locked keyring that still answered the probe)
     * loads as it is, made owner-only, with one WARN; the write never happened, so nothing is downgraded. Any other
     * failure throws as before: a protected value whose rewrite fails, the vault-locked policy, a folder or file that
     * cannot be made owner-only.
     */
    private fun upgradeOrKeepPlain(
        raw: String,
        plaintext: String,
    ) {
        try {
            saveSerialized { plaintext }
        } catch (e: CredentialBackendUnavailableException) {
            if (AtRestProtection.of(raw) != AtRestProtection.PLAINTEXT) throw e
            OwnerOnly.requireFile(file)
            // The message, as the "Failed to load" line below logged it before (it names no path here); never the value.
            val named = org.krost.unidrive.io.LogPath.of(file)
            log.warn("Credential file {} stays unencrypted: protecting it failed ({}); loaded as it is", named, e.message)
            log.debug("Credential file {} is {}", named, file)
        }
    }

    /**
     * Persists [value] atomically (see [OwnerOnlyAtomicWrite]): a concurrent reader sees the old or the new
     * contents, never a half-written file. On filesystems that reject `ATOMIC_MOVE` (some Windows network
     * shares) it falls back to `REPLACE_EXISTING`, which shrinks the race window but does not close it.
     *
     * The directory and the file are made owner-only ([OwnerOnly]); throws [java.io.IOException] when that
     * fails, checking the directory before the file is written.
     */
    public fun save(value: T) {
        saveSerialized { json.encodeToString(serializer, value) }
    }

    /**
     * Like [save], and may replace a file sealed under a key this process lacks: for a sign-in, which brings new
     * credentials from the account. [save] stays strict, so a refresh in a locked process never downgrades a sealed file.
     */
    public fun saveReplacingSealed(value: T) {
        saveSerialized(replaceSealed = true) { json.encodeToString(serializer, value) }
    }

    private fun saveSerialized(
        replaceSealed: Boolean = false,
        serialize: () -> String,
    ) {
        Files.createDirectories(dir)
        OwnerOnly.requireDirectory(dir)
        val previousReference = if (Files.exists(file)) Files.readString(file) else null
        val id = canonicalId()
        val backend = protector
        var onDisk: String? = null
        var committed = false
        try {
            // The write asks for the bytes only once its owner-only temp file exists, then syncs them before the
            // move, so a power loss never leaves a renamed-but-empty credential file.
            OwnerOnlyAtomicWrite.replace(file, {
                val serialized = serialize()
                val written =
                    protector?.let { p ->
                        if (replaceSealed && p is KeyedCredentialProtector) p.protectReplacingSealed(id, serialized) else p.protect(id, serialized)
                    } ?: serialized
                onDisk = written
                written.toByteArray(Charsets.UTF_8)
            })
            committed = true
            OwnerOnly.requireFile(file)
            if (backend != null) settleSuperseded(backend, previousReference)
        } finally {
            if (!committed && backend != null) {
                val reference = onDisk
                if (reference != null) runCatching { backend.discard(id, reference) }
            }
        }
    }

    // The prior version is discarded under each spelling it may be bound to (an absent entry counts as settled, a
    // failure does not); a reference with any unsettled spelling stays pending and is retried by later writes and
    // starts, never the live reference.
    private fun settleSuperseded(
        backend: CredentialProtector,
        previousReference: String?,
    ) {
        val live = runCatching { Files.readString(file) }.getOrNull()
        superseded.settle(previousReference, live) { reference ->
            val attempts = candidateIds().map { id -> runCatching { backend.discard(id, reference) } }
            attempts.all { it.isSuccess }.also { if (!it) log.warn("Could not remove a superseded protected credential version for {}", file) }
        }
    }

    /** The superseded platform entries of this file whose removal has not succeeded yet. */
    public fun supersededPending(): Int = superseded.pending().size

    /**
     * Rewrites the file under the protection the protector now asks for, without parsing it (so a file that no
     * longer parses migrates too). Returns true when rewritten, false when absent or already protected. A failure
     * throws and leaves the old file as it was.
     */
    public fun migrate(): Boolean {
        val backend = protector ?: return false
        if (!Files.exists(file)) return false
        val raw = withLocalIoRetryBlocking { readFile(file) }
        requireSealReadable(raw)
        val decoded = decodeWithAnyId(backend, raw)
        if (decoded.protected) return false
        saveSerialized { decoded.plaintext }
        return true
    }

    /** Deletes the credential file if it exists. */
    public fun delete() {
        protector?.let { p -> candidateIds().forEach { p.delete(it) } }
        superseded.clear()
        Files.deleteIfExists(file)
    }

    // A file sealed under the vault key is never "legacy plaintext" to a reader without the seal layer.
    private fun requireSealReadable(raw: String) {
        if (raw.startsWith(KeyedCredentialProtector.PREFIX) && protector !is KeyedCredentialProtector) {
            throw CredentialProtectionException("$file is sealed under the vault key; this reader has no credential seal")
        }
    }

    private fun literalId(): String = file.toAbsolutePath().normalize().toString()

    /**
     * The identity the protector binds the stored data to: the file's real path, so that a folder spelled in another case,
     * by its 8.3 short name or through a junction or symlink is one identity (`normalize()` alone keeps the spelling).
     * A file that does not exist yet takes its folder's real path, a folder that does not exist the literal path.
     */
    private fun canonicalId(): String =
        runCatching { file.toRealPath().toString() }
            .recoverCatching { dir.toRealPath().resolve(fileName).toString() }
            .getOrElse { literalId() }

    /** The canonical identity first, then the literal one that every file written before the canonical id is bound to. */
    private fun candidateIds(): List<String> = listOf(canonicalId(), literalId()).distinct()

    private fun decodeWithAnyId(
        backend: CredentialProtector,
        raw: String,
    ): CredentialData {
        var first: CredentialProtectionException? = null
        for (id in candidateIds()) {
            try {
                return backend.decode(id, raw)
            } catch (e: CredentialProtectionException) {
                first = first ?: e
            }
        }
        throw first ?: CredentialProtectionException("no credential identity for $file")
    }
}
