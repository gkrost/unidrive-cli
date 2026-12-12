package org.krost.unidrive.cli

/**
 * gkrost/unidrive-cli#1392: a bare `--version` / `-V` prints the lines [Main.VersionProvider] prints, without
 * starting logback (the startup banner and its file appender), building picocli's reflective model of the whole
 * command tree, or loading any extension. It reads no config and no vault. Any other argument list, including
 * `-c <dir> --version`, takes the normal path. True when it printed.
 */
internal fun printVersionFastPath(
    args: Array<String>,
    out: java.io.PrintStream,
): Boolean {
    if (args.size != 1 || (args[0] != "--version" && args[0] != "-V")) return false
    BuildInfoReport.versionLines().forEach(out::println)
    out.flush()
    return true
}
