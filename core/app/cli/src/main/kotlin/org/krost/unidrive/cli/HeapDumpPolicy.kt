package org.krost.unidrive.cli

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * The OOM heap dump is opt-in (GHSA-2gr6, owner decision 2026-11-27): a dump holds the decrypted tokens, the vault
 * passphrase and the X-tra master key. [DaemonAutospawn] adds `-XX:+HeapDumpOnOutOfMemoryError` and its fixed
 * per-profile file only when [askedFor] and the diagnostics dir is owner-only; the launcher templates
 * (dist/launcher/unidrive.ps1.tmpl, unidrive.sh.tmpl) apply the same rule. Dumps older than [MAX_AGE] are deleted
 * at every start ([prune]).
 */
internal object HeapDumpPolicy {
    /** The environment variable that asks for the dump; exactly "1" asks. */
    const val VARIABLE = "UNIDRIVE_HEAP_DUMP"

    /** How long a dump is kept: a dump is for debugging one crash, not for keeping. */
    val MAX_AGE: Duration = Duration.ofDays(7)

    /** Whether [VARIABLE] asks for the OOM heap dump: exactly "1". */
    fun askedFor(env: (String) -> String?): Boolean = env(VARIABLE)?.trim() == "1"

    /** Deletes the `*.hprof` files in [dir] last written more than [MAX_AGE] before [now]; never fails. */
    fun prune(
        dir: Path,
        now: Instant,
    ) {
        runCatching {
            if (!Files.isDirectory(dir)) return
            Files.newDirectoryStream(dir, "*.hprof").use { files ->
                for (file in files) {
                    runCatching {
                        if (Files.getLastModifiedTime(file).toInstant().isBefore(now.minus(MAX_AGE))) Files.deleteIfExists(file)
                    }
                }
            }
        }
    }
}
