package org.krost.unidrive.cli

import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.SyncConfig
import java.nio.file.Files
import java.nio.file.Path

/**
 * archive#1194: the running engine processes a `deploy` must stop before it overwrites the jar. `ProcessHandle`'s command
 * line reads empty for them on Windows (measured: the old kill step matched nothing while two daemons held the jar,
 * and the copy failed on the lock), so the holders are found by their profiles' `.lock.pid` sidecars instead: every
 * live lock holder under the config dir is stopped — a daemon gracefully through the `daemon.shutdown` verb (clean
 * state.db close, socket cleanup), anything else (a sync, which has no IPC listener) by a forceful destroy, the same
 * last resort `daemon stop` uses. The deploy task loads this class from the freshly built jar and calls [stopAll].
 */
internal class DeployedProcessStopper(
    private val profileDirs: () -> List<Path>,
    private val lockPid: (Path) -> LockPidReadResult = ::readLockPid,
    private val holderAlive: (pid: Long, pidFile: Path) -> Boolean,
    private val requestShutdown: (IpcEndpoint) -> ShutdownReply,
    private val awaitExit: (pid: Long, timeoutMs: Long) -> Boolean,
    private val destroyForcibly: (pid: Long) -> Unit,
) {
    /** One line per profile it acted on; empty when nothing held a profile. */
    fun stopAll(): List<String> = profileDirs().mapNotNull { dir -> dir.fileName?.toString()?.let { stopProfile(dir, it) } }

    private fun stopProfile(
        dir: Path,
        name: String,
    ): String? {
        val pidFile = dir.resolve(".lock.pid")
        return when (val lock = lockPid(pidFile)) {
            is LockPidReadResult.Absent -> null
            is LockPidReadResult.Malformed -> "profile '$name': unreadable .lock.pid ('${lock.raw}'); stop it by hand if it runs"
            is LockPidReadResult.Present ->
                if (!holderAlive(lock.contents.pid, pidFile)) null else stopHolder(dir, name, lock.contents)
        }
    }

    private fun stopHolder(
        dir: Path,
        name: String,
        holder: LockPidContents,
    ): String {
        val pid = holder.pid
        if (holder.modeToken == "daemon") {
            val endpoint = IpcEndpoint(IpcServer.defaultSocketPath(name), dir, name)
            var reply: ShutdownReply = ShutdownReply.Unavailable
            val outcome =
                stopDaemonProcess(
                    requestShutdown = { requestShutdown(endpoint).also { reply = it } == ShutdownReply.Accepted },
                    awaitExit = { timeoutMs -> awaitExit(pid, timeoutMs) },
                    destroy = { destroyForcibly(pid) },
                    gracefulDeadlineMs = GRACEFUL_DEADLINE_MS,
                    forcedDeadlineMs = FORCED_DEADLINE_MS,
                    refused = { reply.isPresenceRefusal() },
                )
            return when (outcome) {
                DaemonStopOutcome.GRACEFUL -> "stopped the daemon of '$name' (pid $pid) over IPC"
                DaemonStopOutcome.FORCED -> "terminated the daemon of '$name' (pid $pid): it did not stop gracefully"
                DaemonStopOutcome.FAILED -> "could NOT stop the daemon of '$name' (pid $pid); run `unidrive -p $name daemon stop` and re-deploy"
                DaemonStopOutcome.REFUSED ->
                    throw DeployStopRefusedException(
                        "the daemon of '$name' (pid $pid) needs a presence proof to stop. Run `unidrive -p $name daemon stop` and re-deploy.",
                    )
            }
        }
        val what = holder.modeToken ?: "process"
        destroyForcibly(pid)
        return if (awaitExit(pid, FORCED_DEADLINE_MS)) {
            "terminated the $what of '$name' (pid $pid)"
        } else {
            "could NOT stop the $what of '$name' (pid $pid); stop it by hand and re-deploy"
        }
    }

    companion object {
        // gkrost/unidrive-cli#72: as `daemon stop` waits (the upload drain included).
        private const val GRACEFUL_DEADLINE_MS: Long = DaemonStopCommand.STOP_DEADLINE_MS

        private const val FORCED_DEADLINE_MS: Long = 5_000

        /** The production wiring for the config dir the engine itself resolves (UNIDRIVE_CONFIG_DIR, XDG, APPDATA). */
        @JvmStatic
        fun stopAllInDefaultConfigDir(): List<String> = stopAll(SyncConfig.defaultConfigDir())

        /** The production wiring: every profile directory under [configDir]. */
        @JvmStatic
        fun stopAll(configDir: Path): List<String> {
            // Keep the handle captured during validation. Looking the PID up again after the graceful deadline
            // (GRACEFUL_DEADLINE_MS) could target an unrelated process that has since inherited it.
            val holders = mutableMapOf<Long, ProcessHandle>()
            return DeployedProcessStopper(
                profileDirs = {
                    if (Files.isDirectory(configDir)) {
                        Files.list(configDir).use { stream -> stream.filter { Files.isDirectory(it) }.toList() }
                    } else {
                        emptyList()
                    }
                },
                holderAlive = { pid, pidFile ->
                    val handle = ProcessHandle.of(pid).orElse(null)
                    if (handle != null && handle.isAlive && isLockHolderAlive(pid, pidFile)) {
                        holders[pid] = handle
                        true
                    } else {
                        false
                    }
                },
                requestShutdown = { endpoint -> requestDaemonShutdownReply(endpoint) },
                awaitExit = { pid, timeoutMs -> holders[pid]?.let { awaitProcessExit(it, timeoutMs) } ?: true },
                destroyForcibly = { pid -> holders[pid]?.takeIf { it.isAlive }?.destroyForcibly() },
            ).stopAll()
        }
    }
}

/** A daemon refused `daemon.shutdown` for want of a presence proof; the deploy task fails on this one, by its name. */
internal class DeployStopRefusedException(
    message: String,
) : IllegalStateException(message)
