package org.krost.unidrive.cli

import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.ProfileMode
import picocli.CommandLine
import picocli.CommandLine.Command
import picocli.CommandLine.ParentCommand
import java.util.concurrent.Callable

/** Runs the long-lived process appropriate for the selected profile's fixed mode. */
@Command(
    name = "autostart",
    description = ["Run the selected profile's mirror watcher or mount daemon"],
    mixinStandardHelpOptions = true,
)
class AutostartCommand : Callable<Int> {
    @ParentCommand
    lateinit var parent: Main

    override fun call(): Int {
        val profile = parent.resolveCurrentProfile()
        val mode = parent.requireAnyProfileMode(profile, "autostart")
        val holder = liveProfileHolder(parent.providerConfigDir().resolve(".lock"))
        if (holder != null) {
            println(alreadyServedLine(profile.name, holder))
            return 0
        }
        return CommandLine(Main()).execute(
            *autostartArguments(mode, profile.name, parent.configDir, parent.verbose).toTypedArray(),
        )
    }
}

internal fun autostartArguments(
    mode: ProfileMode,
    profileName: String,
    configDir: String?,
    verbose: Boolean,
): List<String> = buildList {
    configDir?.let {
        add("--config-dir")
        add(it)
    }
    add("--provider")
    add(profileName)
    if (verbose) add("--verbose")
    when (mode) {
        ProfileMode.MOUNT -> addAll(listOf("daemon", "run"))
        ProfileMode.MIRROR -> addAll(listOf("sync", "--watch"))
    }
}

/**
 * #1518: the live holder of the profile lock at [lockFile] that serves the profile, or null. A stale lock file or a dead
 * holder holds no OS lock, so it returns null and the start goes on (and takes the lock over). Serving means running
 * until stopped: a `daemon`, or a SYNC holder whose command line ([arguments] of its PID) is `sync --watch` or
 * `autostart`. Every one-shot that takes the lock (`sync`, `get`, `free`, `pin`, `auth`, ...) stamps SYNC too and serves
 * nothing once it ends (#1529 review). A holder of unknown mode, or whose command line cannot be read or parsed, also
 * returns null: the start then fails on the lock as before, with its exit 1, and the unit retries.
 */
internal fun liveProfileHolder(
    lockFile: java.nio.file.Path,
    arguments: (Long) -> List<String>? = ::processArguments,
): ProcessLock.HolderInfo? {
    val probe = ProcessLock(lockFile)
    val hold = probe.tryHoldReadOnly()
    if (hold != null) {
        hold.close()
        return null
    }
    val holder = probe.readLiveHolderInfo() ?: return null
    return when (holder.mode) {
        ProcessLock.Mode.DAEMON -> holder
        ProcessLock.Mode.SYNC -> holder.takeIf { arguments(it.pid)?.let(::isLongRunningCli) == true }
        else -> null
    }
}

// The command line pid was started with, or null when the platform does not disclose it (Windows often does not). On
// Linux /proc holds it whole; the JDK's own reading gives up on one longer than 4 KiB.
private fun processArguments(pid: Long): List<String>? {
    val cmdline = runCatching { java.nio.file.Files.readAllBytes(java.nio.file.Path.of("/proc", pid.toString(), "cmdline")) }.getOrNull()
    if (cmdline != null && cmdline.isNotEmpty()) return String(cmdline, Charsets.UTF_8).trimEnd('\u0000').split('\u0000')
    return ProcessHandle.of(pid).flatMap { it.info().arguments() }.map { it.toList() }.orElse(null)
}

/**
 * Whether a JVM command line runs this CLI as `sync --watch` or `autostart`. The CLI's own arguments follow `-jar <jar>`
 * (the launchers) or the main class; they are parsed as this build parses them, so a profile or a path that happens
 * to be called `autostart` is not taken for the verb. Anything else, or arguments this build cannot parse, is false.
 */
@Suppress("SpreadOperator") // one parse of a short argument list; picocli takes no List
internal fun isLongRunningCli(jvmArguments: List<String>): Boolean {
    val jar = jvmArguments.indexOf("-jar")
    val start = if (jar >= 0) jar + 2 else jvmArguments.indexOf(MAIN_CLASS).takeIf { it >= 0 }?.plus(1) ?: return false
    val verb =
        try {
            CommandLine(Main()).parseArgs(*jvmArguments.drop(start).toTypedArray()).subcommand() ?: return false
        } catch (_: CommandLine.ParameterException) {
            return false
        }
    return when (verb.commandSpec().name()) {
        "autostart" -> true
        "sync" -> verb.hasMatchedOption("--watch")
        else -> false
    }
}

private const val MAIN_CLASS = "org.krost.unidrive.cli.MainKt"

/** The one line `autostart` prints, then exits 0, when [holder] already serves [profile]; systemd keeps the unit inactive. */
internal fun alreadyServedLine(
    profile: String,
    holder: ProcessLock.HolderInfo,
): String {
    val by = if (holder.mode == ProcessLock.Mode.DAEMON) "`unidrive daemon`" else "`unidrive sync --watch`"
    return "Profile '$profile' is already served by $by (PID ${holder.pid}); nothing to start."
}
