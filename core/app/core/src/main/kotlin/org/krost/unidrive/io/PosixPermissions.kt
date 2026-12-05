package org.krost.unidrive.io

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission

/**
 * Gives [path] owner-only permissions where the file system has a POSIX attribute view (Linux, macOS); a no-op
 * elsewhere, where [OwnerOnly] sets an owner-only ACL instead. `ownerRwx` true is `rwx------` (a token directory), false
 * is `rw-------` (a token file).
 */
public fun setPosixPermissionsIfSupported(
    path: Path,
    ownerRwx: Boolean = false,
) {
    val view =
        Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
            ?: return
    val perms =
        if (ownerRwx) {
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            )
        } else {
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
            )
        }
    view.setPermissions(perms)
}
