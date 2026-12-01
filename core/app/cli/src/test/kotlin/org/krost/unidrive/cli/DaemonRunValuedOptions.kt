package org.krost.unidrive.cli

import picocli.CommandLine

/** The long names of the options of `daemon run` that take a value, read from the command itself (gkrost/unidrive-cli#201). */
internal object DaemonRunValuedOptions {
    fun fromCommand(): Set<String> =
        CommandLine(DaemonRunCommand()).commandSpec.options()
            .filter { !it.usageHelp() && !it.versionHelp() && it.arity().max() > 0 }
            .flatMap { it.names().toList() }
            .filter { it.startsWith("--") }
            .toSet()
}

/** The options of the global command and of `sync` that take a value, read from the commands (the launchers skip those values). */
internal object LauncherValuedOptions {
    private fun valued(command: Any): Set<String> =
        CommandLine(command).commandSpec.options()
            .filter { !it.usageHelp() && !it.versionHelp() && it.arity().max() > 0 }
            .flatMap { it.names().toList() }
            .toSet()

    /** -c/--config-dir and -p/--provider: the value of one of these is never the command. */
    fun global(): Set<String> = valued(Main())

    fun sync(): Set<String> = valued(SyncCommand())
}
