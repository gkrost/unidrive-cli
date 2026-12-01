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
 * UD-344: shared credential-file load / save / delete with the
 * UD-312 atomic-write invariant baked in.
 *
 * Pre-UD-344 OneDrive, HiDrive and Internxt each implemented the same
 * "load from $dir/$file → parse → discard on parse error" + "write
 * → chmod 600" flow. OneDrive added UD-312 (atomic-move + shape
 * guard) on top. HiDrive and Internxt copied the basic flow **without
 * UD-312** — both had a real (small) crash-window race the UD-312
 * OneDrive comment explicitly identifies.
 *
 * Lifted here so:
 *   - HiDrive + Internxt inherit UD-312 atomic-write —
 *     partial-write crashes no longer leave corrupted credential files.
 *   - OneDrive's existing `hasPlausibleAccessTokenShape()` shape
 *     guard wires through the optional [validate] hook.
 *
 * Construction is configuration only; no I/O happens until [load],
 * [save] or [delete] is called.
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
     * Load and parse the credential file. Returns `null` if:
     *   - the file does not exist, or
     *   - parsing throws (treated as corrupt JSON; logged and swallowed
     *     so the caller falls through to a fresh authentication path), or
     *   - [validate] returns `false` (UD-312 lineage — caller-supplied
     *     shape guard for "syntactically parseable but obviously bad",
     *     e.g. empty access_token).
     *
     * Every other failure throws rather than reading as "signed out": a [CredentialProtectionException] and any
     * I/O failure on a file that exists (a lock that outlasts the one retry, a permission error) propagate to the
     * caller (windows#454 item 3). Only a missing file, corrupt content and a failed [validate] are `null`.
     */
    public fun load(): T? = load(migrate = true)

    /**
     * Load and parse like [load], with the legacy-plaintext migration optional. `migrate = false`
     * decodes and validates **without writing**: a diagnostic tool that only reads (the gated live
     * captures, gkrost/unidrive-cli#407 review) must not rewrite the profile's file or change its
     * permissions as a side effect of loading. Ordinary callers keep [load], whose migration removes
     * any plaintext from disk before parsing.
     */
    public fun load(migrate: Boolean): T? {
        if (!Files.exists(file)) return null
        if (migrate && protector != null && superseded.pending().isNotEmpty()) settleSuperseded(protector, null)

        return try {
            // windows#454 item 3: a locked file (an antivirus, a backup tool) is not "not signed in" — it is an I/O
            // failure, and reading it as null sent the daemon into a needless re-sign-in (CredentialProtector's own
            // contract). One retry through the local-I/O lock window; every non-missing failure then propagates.
            val raw = withLocalIoRetryBlocking { readFile(file) }
            requireSealReadable(raw)
            val decoded = protector?.let { decodeWithAnyId(it, raw) }
            if (migrate && decoded != null && !decoded.protected) {
                // Protect even malformed legacy content before parsing it. This removes any
                // plaintext tokens from disk without making migration depend on valid JSON. The decoded text, not
                // the raw file: a re-seal (#797) rewrites a value that was protected by another layer.
                saveSerialized { decoded.plaintext }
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
            // A decode error's message quotes the JSON it choked on, which for a credential file is the
            // secret itself; name the shape instead (issue#83 E).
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
     * Persist [value] atomically.
     *
     * UD-312 invariant: write to a sibling `.tmp` file (owner-only,
     * synced, see [OwnerOnlyAtomicWrite]) then
     * `Files.move(... ATOMIC_MOVE)` so any concurrent reader (another
     * coroutine on the same JVM, or the MCP / tray reading the same
     * file) sees either the old contents or the new contents — never
     * a half-written truncate-and-rewrite. Falls back to a non-atomic
     * `REPLACE_EXISTING` move on filesystems that reject `ATOMIC_MOVE`
     * (some Windows network shares); the race window shrinks but doesn't
     * fully close — that's a documented limitation.
     *
     * Side-effects: the directory and the file are made reachable by the
     * current user only ([OwnerOnly]: `rwx------` / `rw-------` on POSIX,
     * an owner-only ACL on Windows). Throws [java.io.IOException] when
     * that fails; the directory is checked before the file is written.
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
            // The shared write (OwnerOnlyAtomicWrite) asks for the bytes only once its owner-only temp file exists, then syncs
            // them and moves the file over [file]: a reader sees the old contents or the new ones, never a torn file, and a
            // power loss never leaves a renamed-but-empty credential file.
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

    // #1182: the prior version is discarded under each spelling it may be bound to (an absent entry counts as settled for that
    // spelling, a failure does not); a reference with any unsettled spelling is kept
    // pending and retried by every later write and start, never the live reference.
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

    /** The superseded platform entries of this file whose removal has not succeeded yet (#1182). */
    public fun supersededPending(): Int = superseded.pending().size

    /**
     * gkrost/unidrive-cli#1016: rewrites the file under the protection the protector now asks for, without parsing it
     * (the same rewrite [load] does for a value that reads as unprotected, so a file that no longer parses migrates too).
     * Returns true when the file was rewritten, false when it is absent or already as the protector wants it. The write
     * is [save]'s atomic replace: a failure throws and leaves the old file as it was.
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

    /** Delete the credential file if it exists. No-op otherwise. */
    public fun delete() {
        protector?.let { p -> candidateIds().forEach { p.delete(it) } }
        superseded.clear()
        Files.deleteIfExists(file)
    }

    // #797: a file sealed under the vault key is never "legacy plaintext" to a reader without the seal layer.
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
