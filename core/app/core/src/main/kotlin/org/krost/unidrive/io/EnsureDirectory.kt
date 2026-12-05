package org.krost.unidrive.io

import java.nio.file.Files
import java.nio.file.Path

/**
 * Creates [dir] only when it does not exist: `Files.createDirectories` on an existing directory throws and catches a
 * `FileAlreadyExistsException` inside the JDK, which a store calling it on every write pays for each time. [create] is a test seam.
 */
fun ensureDirectory(
    dir: Path,
    create: (Path) -> Unit = { Files.createDirectories(it) },
) {
    if (!Files.isDirectory(dir)) create(dir)
}
