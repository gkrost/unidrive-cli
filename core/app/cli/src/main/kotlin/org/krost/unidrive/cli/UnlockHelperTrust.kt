package org.krost.unidrive.cli

import org.krost.unidrive.io.OwnerOnly
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

/**
 * The helper path is trusted like the engine's own binary (docs/dev/specs/unlock-helper-protocol.md):
 * whoever can replace the helper receives the vault passphrase. POSIX: the helper file and the folder
 * that holds it must not be writable by group or others and must be owned by the current user or root.
 * Read and execute bits are not looked at (an installed helper is normally `rwxr-xr-x`), so
 * `OwnerOnly.grantProblem` does not fit here. Windows is unchanged: no ACL or signature check
 * (Authenticode or a hash in the vault is deferred, gkrost/unidrive-cli#1044).
 */
internal object UnlockHelperTrust {
    const val CODE = "helper_untrusted"

    private val writableByOthers = setOf(PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE)

    /** Null when [helper] may be run; otherwise why not. Both the configured path and what it resolves to are judged. */
    fun problem(helper: Path): String? {
        if (!Files.getFileStore(helper).supportsFileAttributeView("posix")) return null
        return try {
            val real = helper.toRealPath()
            listOfNotNull(real, real.parent, helper.toAbsolutePath().parent?.toRealPath()).distinct().firstNotNullOfOrNull { entryProblem(it) }
        } catch (e: java.io.IOException) {
            "its permissions cannot be read: ${e.message ?: e.javaClass.name}"
        }
    }

    /** Root or the current user may own the helper and its folder; anyone else could have planted it. */
    internal fun ownerAccepted(
        uid: Int,
        currentUid: Int,
    ): Boolean = uid == 0 || uid == currentUid

    private fun entryProblem(path: Path): String? {
        val mode = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
        val extra = mode.intersect(writableByOthers)
        if (extra.isNotEmpty()) return "$path is writable by ${if (PosixFilePermission.OTHERS_WRITE in extra) "others" else "its group"}"
        val owner = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int
        if (!ownerAccepted(owner, OwnerOnly.posixUid())) return "$path is owned by uid $owner, not by the current user or root"
        return null
    }
}
