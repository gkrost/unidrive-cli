package org.krost.unidrive.auth

import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import java.nio.file.Files
import java.nio.file.Path

/**
 * gkrost/unidrive-cli#1182: the platform references (Secret Service / Keychain revisions) of credential versions that a
 * write replaced and whose removal has not succeeded yet. They are kept in a sidecar file next to the credential file, so
 * a removal that failed is retried on the next write or the next start instead of leaving the old entry in the keyring.
 * Only the opaque references are stored, never a secret: anything that does not look like a short reference is not kept.
 */
internal class SupersededReferences(
    dir: Path,
    fileName: String,
    private val readLines: (Path) -> List<String> = Files::readAllLines,
) {
    private val file: Path = dir.resolve("$fileName.superseded")

    fun pending(): List<String> = readPending() ?: emptyList()

    /** The pending references; empty when the sidecar is absent, null when it exists but cannot be read (its entries are unknown). */
    private fun readPending(): List<String>? =
        if (Files.exists(file)) {
            runCatching { readLines(file).filter { it.isNotBlank() } }.getOrNull()
        } else {
            emptyList()
        }

    /**
     * Tries to remove [added] and every pending reference through [discard] (true when it removed one), never touching
     * [live]; the ones that could not be removed stay pending. Never throws: a store that cannot remove must not block a write.
     */
    fun settle(
        added: String?,
        live: String?,
        discard: (String) -> Boolean,
    ) {
        val before = readPending()
        val addedReference = added?.takeIf(::looksLikeReference)
        if (before == null) {
            // Unreadable sidecar: its earlier entries are unknown, so the file stays untouched (never deleted, never
            // overwritten with only the new reference) and the next write or start retries once it can be read.
            if (addedReference != null && addedReference != live) runCatching { discard(addedReference) }
            return
        }
        val candidates = (before + listOfNotNull(addedReference)).distinct().filter { it != live }
        val remaining = candidates.filterNot { runCatching { discard(it) }.getOrDefault(false) }
        runCatching {
            if (remaining.isEmpty()) {
                Files.deleteIfExists(file)
            } else if (remaining != before) {
                OwnerOnlyAtomicWrite.replace(file, remaining.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))
            }
        }
    }

    fun clear() {
        runCatching { Files.deleteIfExists(file) }
    }

    private fun looksLikeReference(value: String): Boolean = value.length <= MAX_REFERENCE && REFERENCE.matches(value)

    private companion object {
        const val MAX_REFERENCE = 200
        val REFERENCE = Regex("[A-Za-z0-9._:-]+")
    }
}
