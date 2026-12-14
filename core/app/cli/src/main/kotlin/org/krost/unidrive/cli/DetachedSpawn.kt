package org.krost.unidrive.cli

import org.krost.unidrive.io.Os
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * gkrost/unidrive-cli#455: starts [command] so that it outlives the client's terminal. Redirecting the output alone does
 * not: the child stays in the terminal's foreground process group, so a Ctrl+C (SIGINT) or closing the terminal (SIGHUP)
 * stopped the daemon with the client. Off Windows the child runs under `setsid` (a session of its own, no controlling
 * terminal) and reads nothing from the client: stdin is the null device. `setsid` execs the command in the same process
 * (the child is no process group leader), so the returned [Process] is the daemon and its exit code is the daemon's. With
 * no `setsid` on the PATH the child starts as before. On Windows stdin is the null device (`NUL`) as well, and every
 * standard handle goes to a file or the null device: the JDK starts a child with CREATE_NO_WINDOW only while none of its
 * standard handles is the parent's own (ProcessImpl_md.c), and with that flag the child gets a console of its own, so a
 * Ctrl+C or the closing of the client's console does not reach it. A client that runs inside a job object that kills its
 * members on close would still take the daemon with it (that needs CREATE_BREAKAWAY_FROM_JOB, which the JDK does not set).
 */
internal fun startDetached(
    command: List<String>,
    logFile: Path,
    windows: Boolean = Os.isWindows(),
    setsid: () -> Path? = ::setsidOnPath,
): Process {
    Files.createDirectories(logFile.parent)
    preservePreviousConsoleLog(logFile)
    val pb = ProcessBuilder(detachedCommand(command, windows, setsid))
    pb.redirectErrorStream(true)
    pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()))
    pb.redirectInput(ProcessBuilder.Redirect.from(nullDevice(windows)))
    return pb.start()
}

/** gkrost/universal-drive-core#1455: how many earlier generations of the console log a new start keeps. */
internal const val CONSOLE_LOG_GENERATIONS = 2

/**
 * issue#37 / #1455: the previous console logs survive a new detached start. The engine side starts the daemon's console
 * output into one file (the autospawn's `daemon-spawn.log`); the existing log is renamed to `<name>.previous`, the one
 * before it to `<name>.previous.2`, and so on up to [keep] generations (the oldest gives way), so every start begins with
 * its own fresh file and the start before a failed one is not the only one left. A rename that fails (a file held open,
 * the folder unwritable, an unreadable generation) is not a failed start: that step is skipped, the child then appends or
 * starts fresh as before, and nothing already kept is lost.
 */
internal fun preservePreviousConsoleLog(
    logFile: Path,
    keep: Int = CONSOLE_LOG_GENERATIONS,
    move: (Path, Path) -> Unit = { from, to -> Files.move(from, to, StandardCopyOption.REPLACE_EXISTING) },
) {
    if (keep < 1 || !Files.exists(logFile)) return
    fun generation(n: Int): Path =
        logFile.resolveSibling(logFile.fileName.toString() + if (n == 1) ".previous" else ".previous.$n")
    // The head moves first, to a name of its own: a log that cannot be renamed (Windows, still held open by a stopping
    // daemon) then leaves every kept generation as it was, instead of losing the oldest to a shift nothing replaces.
    val moving = logFile.resolveSibling(logFile.fileName.toString() + ".rotating")
    if (runCatching { move(logFile, moving) }.isFailure) return
    for (n in keep - 1 downTo 1) {
        if (Files.exists(generation(n))) runCatching { move(generation(n), generation(n + 1)) }
    }
    // The last move failing leaves the head under its own name again, so the start finds what it left.
    if (runCatching { move(moving, generation(1)) }.isFailure) runCatching { move(moving, logFile) }
}

/** The null device of the platform: what the detached child reads as stdin. */
internal fun nullDevice(windows: Boolean): java.io.File = java.io.File(if (windows) "NUL" else "/dev/null")

/** [command] prefixed with `setsid` off Windows when there is one; unchanged otherwise. */
internal fun detachedCommand(
    command: List<String>,
    windows: Boolean,
    setsid: () -> Path?,
): List<String> {
    if (windows) return command
    val tool = setsid() ?: return command
    return listOf(tool.toString()) + command
}

/** Prefer the system executable, then use the platform PATH fallback. */
private fun setsidOnPath(): Path? {
    val systemPaths = sequenceOf(Path.of("/usr/bin/setsid"), Path.of("/bin/setsid"))
    val pathEntries = System.getenv("PATH").orEmpty()
        .split(java.io.File.pathSeparatorChar)
        .asSequence()
        .filter { it.isNotBlank() }
        .map { Path.of(it, "setsid") }
    return (systemPaths + pathEntries).firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }
}
