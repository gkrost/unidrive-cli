package org.krost.unidrive.cli

import org.krost.unidrive.io.LogPath
import picocli.CommandLine

/**
 * Runs the parsed command (picocli's default, [CommandLine.RunLast]) after [pinSqliteNativeDir] and the per-install
 * log-path key (#1161): after parsing, so `-c` is honoured, and before any command can open a state.db or log a hashed
 * path. The key lives in the config folder, so every process of the install hashes under one key; the roots are not
 * known here and are handed over by the start that knows them ([DaemonRuntime.start]). The daemon goes through `main`
 * too (launcher, autospawn, the Windows client), so this covers it. A key that cannot be made or read never stops a
 * command: LogPath falls back to a key that lives for the process, and the clear path is never the fallback.
 */
internal fun pinSqliteNativeDirStrategy(main: Main): CommandLine.IExecutionStrategy =
    CommandLine.IExecutionStrategy { parseResult ->
        pinSqliteNativeDir(main.baseConfigDir)
        LogPath.use(main.baseConfigDir)
        CommandLine.RunLast().execute(parseResult)
    }
