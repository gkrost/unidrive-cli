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
 * #1518: the live `sync` or `daemon` that holds the profile lock at [lockFile], or null when nothing holds it. A stale
 * lock file or a dead holder holds no OS lock, so it returns null and the start goes on (and takes the lock over). A
 * holder of unknown mode, or one whose identity cannot be read, also returns null: the start then fails on the lock
 * as before, with its exit 1 and its message.
 */
internal fun liveProfileHolder(lockFile: java.nio.file.Path): ProcessLock.HolderInfo? {
    val probe = ProcessLock(lockFile)
    val hold = probe.tryHoldReadOnly()
    if (hold != null) {
        hold.close()
        return null
    }
    return probe.readLiveHolderInfo()?.takeIf { it.mode == ProcessLock.Mode.SYNC || it.mode == ProcessLock.Mode.DAEMON }
}

/** The one line `autostart` prints, then exits 0, when [holder] already serves [profile]; systemd keeps the unit inactive. */
internal fun alreadyServedLine(
    profile: String,
    holder: ProcessLock.HolderInfo,
): String {
    val by = if (holder.mode == ProcessLock.Mode.DAEMON) "`unidrive daemon`" else "`unidrive sync`"
    return "Profile '$profile' is already served by $by (PID ${holder.pid}); nothing to start."
}
