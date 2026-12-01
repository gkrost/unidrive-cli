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
) {
    private val file: Path = dir.resolve("$fileName.superseded")

    fun pending(): List<String> =
        if (Files.exists(file)) {
            runCatching { Files.readAllLines(file).filter { it.isNotBlank() } }.getOrDefault(emptyList())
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
        val before = pending()
        val candidates = (before + listOfNotNull(added?.takeIf(::looksLikeReference))).distinct().filter { it != live }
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
