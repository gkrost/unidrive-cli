package org.krost.unidrive.cli

import org.krost.unidrive.io.childProcessBuilder
import org.krost.unidrive.io.stripPassphrases
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.ProfileInfo
import org.krost.unidrive.sync.ProfileMode
import org.krost.unidrive.sync.SyncEngine
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import picocli.CommandLine.ParentCommand
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * `unidrive mount`: mounts a profile as a FUSE filesystem through the co-daemon and stays in the foreground until the
 * mount is unmounted or stopped. Exit codes: 0 when the co-daemon ended cleanly; 143 on a stop; 64 ([EX_USAGE]) for a
 * co-daemon too old for its arguments; 78 ([EX_CONFIG]) for a refusal that restarting cannot fix — a wrong-mode or
 * modeless profile, a missing co-daemon binary, or a daemon that refused its start with 78 (credentials it cannot
 * sign in with, an IPC setup that could not be made owner-only, a vault that refuses to run locked). In the last case
 * the co-daemon is not started, and the output ends with the daemon's own sign-in hint when it printed one, else
 * with the front-end's advice. The shipped mount unit counts 78 and 143 as a clean stop.
 */
@Command(
    name = "mount",
    description = ["Mount a unidrive profile as a FUSE filesystem (Linux co-daemon)"],
    mixinStandardHelpOptions = true,
)
class MountCommand : Runnable {
    @ParentCommand
    lateinit var parent: Main

    @Parameters(
        index = "0",
        description = ["Local mount point path (must be an empty directory)"],
    )
    lateinit var mountPath: Path

    @Option(
        names = ["--profile"],
        description = ["Profile name (default: resolved via Main -p / default_profile)"],
    )
    var profileNameOverride: String? = null

    override fun run() {
        if (profileNameOverride != null) {
            parent.provider = profileNameOverride
            parent.invalidateProfileCaches()
        }
        val profile = parent.resolveCurrentProfile()
        // archive#603 (U4): the hosting contract, before anything mutates — `mount` is the mount-mode command.
        parent.requireProfileMode(profile, ProfileMode.MOUNT, "mount")
        parent.refuseIfXtraEncryptionDropped(profile) // #1041

        // Per spec unidrive-daemon-design.md §3.3: mount no longer acquires
        // the profile lock. The daemon (which holds Mode.DAEMON) is the
        // authoritative IPC server for the profile. If the daemon is not
        // running, the co-daemon connection refusal below produces a clear
        // operator-facing error pointing at `unidrive daemon run`.
        val socketPath = IpcServer.defaultSocketPath(profile.name)
        // Cache namespace MUST match the daemon's SyncEngine cacheKey
        // (profile.name) so the co-daemon's eviction + crash-recovery scanner
        // walk the same subtree the JVM hydrates into, and so two accounts of
        // the same provider type don't collide on identical remote paths.
        val cacheRoot = SyncEngine.hydrationCacheRoot(
            SyncEngine.defaultHydrationCacheRoot(),
            profile.name,
        )
        val envBinary = System.getenv("UNIDRIVE_MOUNT_BIN")
        val locations = searchLocations()
        val binary = chooseBinary(envBinary, locations)

        if (binary == null || checkBinaryExists(binary) != 0) {
            System.err.println(binaryMissingMessage(envBinary, locations))
            System.err.println(
                "Build manually: cd ../unidrive-mount-linux && cargo build --release " +
                    "&& cp target/release/unidrive-mount ~/.local/lib/unidrive/",
            )
            System.exit(EX_CONFIG)
            return
        }

        // archive#142: the first client connection starts the profile's daemon — a fresh machine's
        // `unidrive mount /path` works without the operator having seen the word "daemon". When the
        // spawn is not possible the co-daemon's own error below still speaks, unchanged.
        val daemonExit =
            daemonSpawnStep(
                profileName = profile.name,
                keyringUnavailable = startWaitsForKeyring(parent, profile),
                ensure = { waitTimeoutMs ->
                    DaemonAutospawn.ensureDaemonRunning(
                        profileName = profile.name,
                        configDir = parent.providerConfigDir(),
                        waitTimeoutMs = waitTimeoutMs,
                    )
                },
            )
        if (daemonExit != null) {
            // The spawner's message ended with the daemon's own line; the mount adds nothing below it.
            System.exit(daemonExit)
            return
        }

        Files.createDirectories(cacheRoot)
        // IPC protocol 2 (archive#632): the co-daemon authenticates every connection with the profile's
        // full-scope token, which the daemon rewrites at each start; the co-daemon re-reads it on
        // every connect. Without these two arguments it cannot connect to a protocol-2 daemon.
        val tokenFile = IpcAuth.tokenFile(parent.providerConfigDir(), IpcAuth.Scope.FULL)
        val argv = buildArgv(binary, mountPath, socketPath, cacheRoot, tokenFile, profile.name)
        val exit = superviseProcess(argv)
        if (exit == EX_USAGE) {
            // A co-daemon older than IPC protocol 2 rejects --ipc-token-file as an unknown argument.
            System.err.println(
                "unidrive mount: co-daemon at $binary rejected its arguments (exit $EX_USAGE). " +
                    "It is likely older than IPC protocol 2: rebuild unidrive-mount-linux and " +
                    "reinstall it (`unidrive-mount --version` must report ipc-protocol 2).",
            )
        } else if (exit != 0) {
            // The co-daemon's inherited stderr already says why it stopped. Ask the daemon before
            // blaming it: only a failed status check may claim it is not running (archive#202).
            val daemonStatus =
                resolveDaemonStatus(
                    answers = DaemonAutospawn.daemonAnswers(profile.name, socketPath, parent.providerConfigDir()),
                    socketExists = Files.exists(socketPath),
                )
            System.err.println(coDaemonExitMessage(exit, profile.name, daemonStatus))
        }
        System.exit(exit)
    }

    /** What the daemon's own status check found after the co-daemon exited. */
    enum class DaemonStatus { ANSWERING, SOCKET_NOT_ANSWERING, NOT_RUNNING }

    @Suppress("TooManyFunctions") // the co-daemon launch helpers, kept together and unit-tested through the companion
    companion object {
        const val EX_CONFIG: Int = 78
        const val EX_USAGE: Int = 64
        const val SIGTERM_GRACE_MS: Long = 10_000

        /** The locations the co-daemon search looks at, in order: per-user first, then the system-wide package path. */
        fun searchLocations(): List<Path> =
            listOf(
                // The per-user location the tarball and `install.sh` write.
                Paths.get(System.getProperty("user.home"), ".local", "lib", "unidrive", "unidrive-mount"),
                // The system-wide location the deb/rpm/AUR packages write.
                Paths.get("/", "usr", "lib", "unidrive", "unidrive-mount"),
            )

        /**
         * The first executable search location. An explicit `UNIDRIVE_MOUNT_BIN` is returned as given:
         * the caller refuses a missing one without falling back.
         */
        fun chooseBinary(envValue: String?, locations: List<Path>): Path? =
            if (!envValue.isNullOrBlank()) {
                Paths.get(envValue)
            } else {
                locations.firstOrNull { Files.isExecutable(it) }
            }

        fun binaryMissingMessage(envValue: String?, locations: List<Path>): String =
            if (!envValue.isNullOrBlank()) {
                "unidrive mount: co-daemon binary not found at $envValue (UNIDRIVE_MOUNT_BIN; no fallback)"
            } else {
                "unidrive mount: co-daemon binary not found (tried ${locations.joinToString(", ")})"
            }

        fun buildArgv(
            binary: Path,
            mountPath: Path,
            socketPath: Path,
            cacheRoot: Path,
            tokenFile: Path,
            profileName: String,
        ): List<String> =
            listOf(
                binary.toString(),
                "--mount",
                mountPath.toString(),
                "--ipc",
                socketPath.toString(),
                "--cache",
                cacheRoot.toString(),
                "--ipc-token-file",
                tokenFile.toString(),
                // Exactly as in config.toml: the profile name is part of the HMAC message.
                "--profile",
                profileName,
            )

        /**
         * The co-daemon's log filter when the operator set none or a blank one (archive#150). Its start and
         * teardown breadcrumbs ("co-daemon starting", "co-daemon shutting down (signal|session ended)")
         * are info-level, so a `warn` default would drop exactly the lines a teardown needs; `info` is
         * also the co-daemon's own default when RUST_LOG is unset.
         */
        const val DEFAULT_RUST_LOG: String = "info"

        fun applyDefaultCoDaemonLogLevel(env: MutableMap<String, String>) {
            if (env["RUST_LOG"].isNullOrBlank()) env["RUST_LOG"] = DEFAULT_RUST_LOG
        }

        /** Maps the status check onto the exit hint's wording: only a missing socket claims "not running". */
        internal fun resolveDaemonStatus(
            answers: Boolean,
            socketExists: Boolean,
        ): DaemonStatus =
            when {
                answers -> DaemonStatus.ANSWERING
                socketExists -> DaemonStatus.SOCKET_NOT_ANSWERING
                else -> DaemonStatus.NOT_RUNNING
            }

        /** The operator hint for a non-zero co-daemon exit; claims "not running" only when the status check said so. */
        fun coDaemonExitMessage(
            exit: Int,
            profileName: String,
            daemonStatus: DaemonStatus,
        ): String {
            val head = "unidrive mount: co-daemon exited with code $exit."
            return when (daemonStatus) {
                DaemonStatus.ANSWERING ->
                    "$head The daemon for profile '$profileName' is running and answering, so the cause is the " +
                        "co-daemon's own (see its output above; run again with RUST_LOG=debug for more)."
                DaemonStatus.SOCKET_NOT_ANSWERING ->
                    "$head The daemon for profile '$profileName' has a socket but did not answer: it may still be " +
                        "starting (run the mount again in a moment) or a killed daemon left a stale socket " +
                        "(check `unidrive -p $profileName daemon status`)."
                DaemonStatus.NOT_RUNNING ->
                    "$head The daemon for profile '$profileName' is not running. " +
                        "Start it with: `unidrive -p $profileName daemon run`."
            }
        }

        fun checkBinaryExists(binary: Path): Int =
            if (Files.isExecutable(binary) || Files.exists(binary)) 0 else EX_CONFIG

        /**
         * Whether the daemon's start will wait for the user keyring: the reading of the daemon's own start gate
         * (`credentialHealthGate`, DaemonCommand.kt), taken here so the mount can wait as long. The vault is left out
         * of the read — it may need a passphrase that nobody can type here, and a profile that starts locked is still
         * mounted. The reading is advisory: one that cannot be taken answers false, and the start keeps the usual wait.
         */
        internal fun startWaitsForKeyring(
            parent: Main,
            profile: ProfileInfo,
        ): Boolean =
            runCatching { keyringUnavailable(parent.checkCredentialHealth(profile, parent.providerConfigDir(), useVault = false)) }
                .getOrDefault(false)

        /**
         * The mount's daemon step: [ensure] is [DaemonAutospawn.ensureDaemonRunning], asked to wait out a locked
         * keyring when [keyringUnavailable] says the start will sit on one; one line on [err] says so before the wait.
         * Returns null when the mount goes on to its co-daemon — a daemon serves, or none does and the co-daemon's own
         * error speaks, as before. Returns [EX_CONFIG] when the daemon this start ran refused with
         * [DAEMON_REFUSAL_EXIT]: the mount ends with that code and never starts the co-daemon.
         */
        internal fun daemonSpawnStep(
            profileName: String,
            keyringUnavailable: Boolean,
            ensure: (waitTimeoutMs: Long) -> Int?,
            err: PrintStream = System.err,
        ): Int? {
            val waitTimeoutMs =
                if (keyringUnavailable) KEYRING_WAIT_BUDGET_MS + KEYRING_WAIT_INTERVAL_MS else DaemonAutospawn.DEFAULT_WAIT_TIMEOUT_MS
            if (keyringUnavailable) {
                err.println(
                    "unidrive mount: waiting up to ${KEYRING_WAIT_BUDGET_MS / 60_000} min for the user keyring (profile '$profileName'); " +
                        "the daemon start is waiting with it",
                )
            }
            val exit = ensure(waitTimeoutMs)
            return if (exit == DAEMON_REFUSAL_EXIT) EX_CONFIG else null
        }

        /** The co-daemon's environment from [parent]: no passphrase variable, the default log level applied. */
        internal fun coDaemonEnv(parent: Map<String, String>): MutableMap<String, String> =
            parent.toMutableMap().also {
                it.stripPassphrases()
                applyDefaultCoDaemonLogLevel(it)
            }

        internal fun coDaemonProcess(argv: List<String>): ProcessBuilder =
            childProcessBuilder(argv).inheritIO().apply {
                val env = coDaemonEnv(environment())
                environment().apply {
                    clear()
                    putAll(env)
                }
            }

        fun superviseProcess(argv: List<String>): Int {
            val proc = coDaemonProcess(argv).start()
            val hook = Thread {
                if (proc.isAlive) {
                    sendSigtermAndWait(proc, SIGTERM_GRACE_MS)
                }
            }
            Runtime.getRuntime().addShutdownHook(hook)
            return try {
                proc.waitFor()
            } finally {
                runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
            }
        }

        fun sendSigtermAndWait(proc: Process, timeoutMillis: Long): Int {
            proc.destroy() // SIGTERM on POSIX per JDK contract
            val exited = proc.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            if (!exited) {
                proc.destroyForcibly()
                proc.waitFor(2, TimeUnit.SECONDS)
            }
            return runCatching { proc.exitValue() }.getOrDefault(143)
        }
    }
}
