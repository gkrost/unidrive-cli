package org.krost.unidrive.io

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * Creates the empty file [file] so that only the current user can reach it, before anything is written to it (#1046).
 * POSIX file systems create it with `rw-------` in one step, with no window with wider modes. Elsewhere it is created
 * plain and then restricted (Windows: the inherited ACL becomes an owner-only one); a restriction that does not take
 * ends in an [IOException] with the file removed again, the way [OwnerOnlyAtomicWrite] refuses an unrestricted temp file.
 * [restrict] and [posix] are the seams a test uses to make the non-POSIX path fail.
 */
@Suppress("TooGenericExceptionCaught") // whatever fails, the file goes and the failure is rethrown unchanged
public fun createOwnerOnlyFile(
    file: Path,
    restrict: (Path) -> OwnerOnly.Outcome = OwnerOnly::restrictFile,
    posix: Boolean = FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
): Path {
    if (posix) {
        return Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }
    Files.createFile(file)
    try {
        val outcome = restrict(file)
        if (!outcome.restricted) throw IOException("Could not restrict $file to the current user: $outcome")
    } catch (e: Exception) {
        runCatching { Files.deleteIfExists(file) }.exceptionOrNull()?.let(e::addSuppressed)
        throw e
    }
    return file
}
