package org.krost.unidrive.io

import java.nio.file.Files
import java.nio.file.Path

/**
 * Makes sure [dir] exists, creating it only when it does not. `Files.createDirectories` on a directory that exists throws and
 * catches a `FileAlreadyExistsException` inside the JDK (a stack trace on Windows, one more `WindowsException`): a store that
 * calls it on every write pays for that on every write (gkrost/unidrive-cli#1087). [create] is the seam of the tests.
 */
fun ensureDirectory(
    dir: Path,
    create: (Path) -> Unit = { Files.createDirectories(it) },
) {
    if (!Files.isDirectory(dir)) create(dir)
}
