package org.krost.unidrive

import org.krost.unidrive.io.Os
import org.krost.unidrive.io.WindowsCaseFlag
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Whether `report.txt` and `Report.txt` are two items or one. A provider declares it ([CloudProvider.caseSensitivity]);
 * the engine folds case for identity wherever the provider or the local file system does, so a case-only twin never
 * lands on the first file.
 */
enum class CaseSensitivity {
    SENSITIVE,

    INSENSITIVE_PRESERVING,
    ;

    val foldsCase: Boolean get() = this == INSENSITIVE_PRESERVING

    companion object {
        /**
         * The case behaviour of [dir]'s own entries; the directory the names live in counts, not its parent (a FAT
         * stick under an ext4 folder, an NTFS folder with its own flag). On Windows the directory's case flag answers.
         * Otherwise one of its entries with a cased letter is looked up again with its case swapped: one file
         * means case folds. Without such an entry the nearest existing path segment is asked. Writes nothing; null
         * when nothing can tell.
         */
        fun ofDirectory(dir: Path): CaseSensitivity? {
            val abs = dir.toAbsolutePath().normalize()
            return ofWindowsFlag(abs) ?: ofChildren(abs) ?: ofNearestSegment(abs)
        }

        private val onWindows: Boolean = Os.of(System.getProperty("os.name")).isWindows

        // The directory's own flag on Windows; null elsewhere, for a path that is no directory, or when it cannot be read.
        private fun ofWindowsFlag(dir: Path): CaseSensitivity? {
            if (!onWindows || !Files.isDirectory(dir)) return null
            val sensitive = runCatching { WindowsCaseFlag.isCaseSensitive(dir) }.getOrNull() ?: return null
            return if (sensitive) SENSITIVE else INSENSITIVE_PRESERVING
        }

        private const val CHILDREN_ASKED = 64

        private fun ofChildren(dir: Path): CaseSensitivity? {
            if (!Files.isDirectory(dir)) return null
            return try {
                Files.newDirectoryStream(dir).use { entries ->
                    entries
                        .asSequence()
                        .take(CHILDREN_ASKED)
                        .mapNotNull { child ->
                            val name = child.fileName?.toString() ?: return@mapNotNull null
                            val swapped = swapCase(name)
                            if (swapped == name) null else probe(child, swapped)
                        }.firstOrNull()
                }
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }

        private fun ofNearestSegment(abs: Path): CaseSensitivity? {
            var p: Path? = abs
            while (p != null && p.fileName != null) {
                val swapped = swapCase(p.fileName.toString())
                if (swapped != p.fileName.toString() && Files.exists(p)) return probe(p, swapped)
                p = p.parent
            }
            return null
        }

        // Whether [path] and its sibling named [swapped] are one file; null when the file system does not say.
        private fun probe(
            path: Path,
            swapped: String,
        ): CaseSensitivity? =
            try {
                val variant = path.resolveSibling(swapped)
                if (Files.exists(variant) && Files.isSameFile(path, variant)) INSENSITIVE_PRESERVING else SENSITIVE
            } catch (_: IOException) {
                null
            } catch (_: SecurityException) {
                null
            }

        /** Fallback when [ofDirectory] cannot tell: Windows and macOS fold. */
        val host: CaseSensitivity =
            Os.of(System.getProperty("os.name")).let { os ->
                if (os.isWindows || os.isMac) INSENSITIVE_PRESERVING else SENSITIVE
            }

        private fun swapCase(name: String): String =
            buildString(name.length) {
                for (c in name) append(if (c.isUpperCase()) c.lowercaseChar() else if (c.isLowerCase()) c.uppercaseChar() else c)
            }
    }
}
