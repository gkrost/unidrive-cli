package org.krost.unidrive.tracking

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/** True on Windows, where access denial goes through ACL entries instead of POSIX bits. */
internal fun isWindows(): Boolean = System.getProperty("os.name", "").lowercase().contains("win")

/**
 * Makes [path] unreadable for the current user the platform's way (a deny ACE for the file
 * owner on Windows, mode 000 on POSIX), returning the restore thunk — or null when the
 * platform cannot deny access this way. The deny is verified with a real probe; the caller
 * skips the test on null.
 */
internal fun denyRead(path: Path): (() -> Unit)? {
    val restore =
        try {
            if (isWindows()) {
                val view = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return null
                val original = view.acl
                val deny =
                    AclEntry
                        .newBuilder()
                        .setType(AclEntryType.DENY)
                        .setPrincipal(view.owner)
                        .setPermissions(
                            AclEntryPermission.READ_DATA,
                            AclEntryPermission.READ_ATTRIBUTES,
                            AclEntryPermission.READ_ACL,
                        ).build()
                view.acl = listOf(deny) + original
                ({ view.setAcl(original) })
            } else {
                if (System.getProperty("user.name") == "root") return null // root reads through mode 000
                val original = Files.getPosixFilePermissions(path)
                Files.setPosixFilePermissions(path, emptySet())
                ({ Files.setPosixFilePermissions(path, original); Unit })
            }
        } catch (_: Exception) {
            return null
        }
    // The applied deny must actually deny: probe with the operation the walk performs.
    return if (runCatching { Files.newDirectoryStream(path).use { } }.isSuccess) {
        restore()
        null
    } else {
        restore
    }
}
