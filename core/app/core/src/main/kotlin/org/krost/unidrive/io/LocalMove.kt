package org.krost.unidrive.io

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Moves [source] to [target] like [Files.move], except for a case-only rename (`report.txt` to `Report.txt`): on a
 * case-insensitive file system that names the same file, the JDK does nothing and the name on disk stays. That
 * case goes through a parking name in the same folder and is put back if the second step fails.
 *
 * [replaceExisting] is [StandardCopyOption.REPLACE_EXISTING] for every other move.
 */
fun moveFile(
    source: Path,
    target: Path,
    replaceExisting: Boolean = false,
) {
    when {
        isCaseOnlyRename(source, target) -> moveThroughParkingName(source, target)
        replaceExisting -> Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        else -> Files.move(source, target)
    }
}

// Same path but for the case, and the file system agrees it is one file (case-insensitive); on a case-sensitive
// one the two are different files and the plain move applies.
private fun isCaseOnlyRename(
    source: Path,
    target: Path,
): Boolean {
    val from = source.toString()
    val to = target.toString()
    return from != to &&
        from.equals(to, ignoreCase = true) &&
        Files.exists(target, LinkOption.NOFOLLOW_LINKS) &&
        runCatching { Files.isSameFile(source, target) }.getOrDefault(false)
}

@Suppress("TooGenericExceptionCaught") // whatever fails, the file is put back and the failure is rethrown unchanged
private fun moveThroughParkingName(
    source: Path,
    target: Path,
) {
    val parked = source.resolveSibling(stagingSiblingName(source.fileName.toString(), ".${UUID.randomUUID()}.tmp"))
    Files.move(source, parked)
    try {
        Files.move(parked, target)
    } catch (e: Exception) {
        runCatching { Files.move(parked, source) }
        throw e
    }
}
