package org.krost.unidrive.cli

import java.nio.file.Path
import java.nio.file.Paths

/**
 * The config directory, resolved once for the `--config-dir` value it was asked for (gkrost/unidrive-cli#1087). Resolving it asks
 * the environment and probes the disk (`SyncConfig.defaultConfigDir`), and every credential check did that again, with a
 * control-flow exception per call on Windows. [resolve] is also the seam of the tests.
 */
internal class ConfigDirCache(
    @Volatile var resolve: (explicitOverride: Path?) -> Path,
) {
    @Volatile
    private var resolved: Pair<String?, Path>? = null

    fun get(given: String?): Path {
        resolved?.let { (forGiven, path) -> if (forGiven == given) return path }
        return resolve(given?.let { Paths.get(it) }).also { resolved = given to it }
    }
}
