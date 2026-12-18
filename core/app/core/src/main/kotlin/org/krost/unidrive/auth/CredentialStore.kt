package org.krost.unidrive.auth

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.krost.unidrive.io.LogPath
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
            // Protect even malformed legacy content before parsing it, so migration does not depend on valid
            // JSON. The decoded text, not the raw file: a re-seal rewrites a value protected by another layer.
            if (migrate && decoded != null) upgradeOrKeep(file, raw, decoded.protected, log) { saveSerialized(keepPlain = false) { decoded.plaintext } }
            val parsed = json.decodeFromString(serializer, decoded?.plaintext ?: raw)
            if (!validate(parsed)) {
                // A local infrastructure path, in clear on purpose (#1161 owner decision); cloud paths are hashed.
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
            // A local infrastructure path, in clear on purpose (#1161 owner decision); cloud paths are hashed.
            log.warn(
                "Credential file at {} is not readable ({}); discarding so the caller refreshes",
                file,
                describeDecodeError(e),
            )
            null
        } catch (e: NoSuchFileException) {
            // A local infrastructure path, in clear on purpose (#1161 owner decision); cloud paths are hashed.
            log.warn("Credential file at {} vanished while it was read; treating as signed out", file, e)
            null
        } catch (e: Exception) {
            // The message of an I/O failure names the path in clear; the WARN names the file by LogPath and the kind.
            val named = LogPath.of(file)
            log.warn("Failed to load credentials from {}: {}", named, e.javaClass.simpleName)
            log.debug("Credential file {} is {}: {}", named, file, e.message)
            throw e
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
        // A sign-in brings a new credential: never kept plain where the store refuses it (#1412, D-A).
        saveSerialized(replaceSealed = true, keepPlain = false) { json.encodeToString(serializer, value) }
    }

    // [keepPlain]: a refresh may keep the form the store refused to replace (#1412): a token that parses as a credential
    // stays plain, or takes the vault seal over the owner-only file where sealing is on; a seal over the owner-only file
    // stays one. Not a sign-in, which brings a new credential, nor a write that only re-protects what is there (a read,
    // [migrate]): that leaves the file untouched.
    private fun saveSerialized(
        replaceSealed: Boolean = false,
        keepPlain: Boolean = true,
        serialize: () -> String,
    ) {
        Files.createDirectories(dir)
        OwnerOnly.requireDirectory(dir)
        val previousReference = if (Files.exists(file)) Files.readString(file) else null
        val keepable =
            previousReference?.takeIf { previous ->
                // Never a store reference, sealed or not: a seal over the owner-only file must not replace one (#1412).
                val platform = previous.removePrefix(KeyedCredentialProtector.PREFIX)
                keepPlain &&
                    CredentialProtectors.REFERENCE_PREFIXES.none { platform.startsWith(it) } &&
                    (AtRestProtection.of(previous) == AtRestProtection.SEALED || runCatching { json.decodeFromString(serializer, previous) }.isSuccess)
            }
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
                        keepFormIfRefused(file, keepable, serialized, log, { (p as? KeyedCredentialProtector)?.sealOverFile(id, serialized) }) {
                            if (replaceSealed && p is KeyedCredentialProtector) p.protectReplacingSealed(id, serialized) else p.protect(id, serialized)
                        }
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
            // A local infrastructure path, in clear on purpose (#1161 owner decision); cloud paths are hashed.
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
        saveSerialized(keepPlain = false) { decoded.plaintext }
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

// #1412 (owner decisions 2026-12-10 and 2026-12-14): after a read, a file that is still plain although a protector is
// set is made owner-only and named once per process in a WARN: where no store exists (the protector read it as
// protected), and where the store refused to take it (a locked keyring, [CredentialUpgradeRefusedException]: nothing was
// written, so nothing is downgraded and a sealed file stays sealed). Any other failure of the rewrite throws: the strict
// Secret Service of Internxt, the vault-locked policy, a file that cannot be made owner-only.
private fun upgradeOrKeep(
    file: Path,
    raw: String,
    protectedAlready: Boolean,
    log: org.slf4j.Logger,
    upgrade: () -> Unit,
) {
    if (!protectedAlready) {
        try {
            upgrade()
            return
        } catch (_: CredentialUpgradeRefusedException) {
            // Kept as it is; a plain one is named below.
        }
    }
    if (AtRestProtection.of(raw) != AtRestProtection.PLAINTEXT) return
    // Not through a link: the permissions of whatever it points at are not this file's to change.
    if (Files.isSymbolicLink(file)) throw java.io.IOException("Credential file ${LogPath.of(file)} is a symbolic link; not restricting its target")
    OwnerOnly.requireFile(file)
    warnPlainOnce(file, log)
}

// A refresh whose protection the store refused keeps the form on disk, never a downgrade: the vault seal over the
// owner-only file where sealing is on ([sealOverFile], over a plain or such a sealed file), else plain over a plain file.
// [keepable] null (a new credential, a sign-in, any other form) is refused.
private fun keepFormIfRefused(
    file: Path,
    keepable: String?,
    serialized: String,
    log: org.slf4j.Logger,
    sealOverFile: () -> String?,
    protect: () -> String,
): String =
    try {
        protect()
    } catch (e: CredentialUpgradeRefusedException) {
        val kept = keepable?.let(AtRestProtection::of)
        val sealed = if (kept == AtRestProtection.PLAINTEXT || kept == AtRestProtection.SEALED) sealOverFile() else null
        when {
            sealed != null -> sealed
            kept == AtRestProtection.PLAINTEXT -> serialized.also { warnPlainOnce(file, log) }
            else -> throw e
        }
    }

private val warnedPlain: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

// Fixed text: a protector's message may name a path in clear.
private fun warnPlainOnce(
    file: Path,
    log: org.slf4j.Logger,
) {
    if (!warnedPlain.add(file.toAbsolutePath().normalize().toString())) return
    val named = LogPath.of(file)
    log.warn("Credential file {} is kept unencrypted (owner-only): no Secret Service takes it now", named)
    log.debug("Credential file {} is {}", named, file)
}
