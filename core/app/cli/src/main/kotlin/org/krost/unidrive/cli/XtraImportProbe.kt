package org.krost.unidrive.cli

import org.krost.unidrive.xtra.createOwnerOnlyExclusively
import java.nio.file.Path
import java.util.UUID

/**
 * The import probe's temp file (gkrost/unidrive-cli#1046 item 11a): created owner-only through [createOwnerOnlyExclusively],
 * because the JDK's default temp file is owner-only on POSIX but inherits the temp folder's access on Windows.
 */
internal object XtraImportProbe {
    // Test seam: runs with the probe's path right after it was written.
    internal var onCreated: (Path) -> Unit = {}

    fun create(
        data: ByteArray,
        tmpDir: Path = Path.of(System.getProperty("java.io.tmpdir")),
    ): Path {
        val probe = tmpDir.resolve("xtra-import-${UUID.randomUUID()}.key")
        createOwnerOnlyExclusively(probe, data)
        onCreated(probe)
        return probe
    }
}
