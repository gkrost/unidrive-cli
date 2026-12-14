package org.krost.unidrive.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.testing.TestScratch
import org.junit.Assume.assumeTrue
import picocli.CommandLine
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MountCommandTest {
    @Test
    fun co_daemon_environment_has_no_passphrase_variables() {
        val env =
            MountCommand.coDaemonEnv(
                mapOf("UNIDRIVE_VAULT_PASS" to "v", "UNIDRIVE_XTRA_PASS" to "x", "PATH" to "/usr/bin"),
            )
        assertFalse("UNIDRIVE_VAULT_PASS" in env)
        assertFalse("UNIDRIVE_XTRA_PASS" in env)
        assertEquals("/usr/bin", env["PATH"])
    }

    private val cmd = CommandLine(Main())

    @Test
    fun `mount command is registered`() {
        val mountCmd = cmd.subcommands["mount"]
        assertNotNull(mountCmd, "mount subcommand should be registered")
    }

    @Test
    fun `mount command has --profile option`() {
        val mountCmd = cmd.subcommands["mount"]!!
        val options = mountCmd.commandSpec.options().map { it.longestName() }
        assertTrue("--profile" in options)
    }

    @Test
    fun `mount command has mount-path positional parameter`() {
        val mountCmd = cmd.subcommands["mount"]!!
        val positionals = mountCmd.commandSpec.positionalParameters()
        assertTrue(positionals.isNotEmpty(), "mount must accept a positional mount path")
    }

    @Test
    fun `buildArgv produces canonical mount, ipc, cache, token and profile arguments`() {
        val binary = Paths.get("/home/u/.local/lib/unidrive/unidrive-mount")
        val mountPoint = Paths.get("/tmp/mnt")
        val socket = Paths.get("/run/user/1000/unidrive-foo.sock")
        val cacheRoot = Paths.get("/home/u/.cache/unidrive/hydration/onedrive")
        val tokenFile = Paths.get("/home/u/.config/unidrive/foo/ipc.token")

        val argv = MountCommand.buildArgv(binary, mountPoint, socket, cacheRoot, tokenFile, "foo")

        // archive#239: assert the argv structure against the inputs' own toString() rather than
        // hard-coded POSIX strings, so the test holds on Windows (where Paths.get renders
        // backslash separators). The pinned contract is the flag order + that each path is
        // passed through verbatim, untransformed.
        assertEquals(
            listOf(
                binary.toString(),
                "--mount",
                mountPoint.toString(),
                "--ipc",
                socket.toString(),
                "--cache",
                cacheRoot.toString(),
                "--ipc-token-file",
                tokenFile.toString(),
                "--profile",
                "foo",
            ),
            argv,
        )
    }

    // IPC protocol 2 (archive#632): a protocol-2 daemon refuses every verb from an unauthenticated
    // connection, so a co-daemon started without the token file and the exact profile name
    // cannot mount at all. If this test is removed or loosened, mount silently breaks again.
    @Test
    fun `buildArgv passes the full-scope token file and the profile name unnormalised`() {
        val profileDir = Paths.get("/home/u/.config/unidrive/caf\u00e9")
        val tokenFile = IpcAuth.tokenFile(profileDir, IpcAuth.Scope.FULL)

        val argv =
            MountCommand.buildArgv(
                Paths.get("/b"), Paths.get("/m"), Paths.get("/s.sock"), Paths.get("/c"), tokenFile, "caf\u00e9",
            )

        assertEquals(tokenFile.toString(), argv[argv.indexOf("--ipc-token-file") + 1])
        assertEquals(profileDir.resolve("ipc.token"), tokenFile, "full scope must use ipc.token, not the read token")
        assertEquals("caf\u00e9", argv[argv.indexOf("--profile") + 1])
    }

    @Test
    fun `buildArgv cache path includes providerId subdirectory`() {
        val binary = Paths.get("/opt/bin/unidrive-mount")
        val mountPoint = Paths.get("/mnt/x")
        val socket = Paths.get("/tmp/x.sock")
        // The load-bearing claim: cache argv ends with /<providerId>, never the bare root.
        val cacheRoot = Paths.get("/home/u/.cache/unidrive/hydration/personal_onedrive")

        val argv = MountCommand.buildArgv(binary, mountPoint, socket, cacheRoot, Paths.get("/t/ipc.token"), "personal_onedrive")

        val cacheIdx = argv.indexOf("--cache")
        assertTrue(cacheIdx >= 0, "argv must contain --cache flag")
        // archive#239: normalize separators so the layout assertions hold on Windows.
        val cacheValue = argv[cacheIdx + 1].replace('\\', '/')
        assertTrue(
            cacheValue.endsWith("/personal_onedrive"),
            "cache path must end with /<providerId>; got: $cacheValue",
        )
        assertTrue(
            cacheValue.contains("/unidrive/hydration/"),
            "cache path must traverse the hydration layout; got: $cacheValue",
        )
    }

    @Test
    fun `hydrationCacheRoot honours providerId suffix under XDG_CACHE_HOME`() {
        // Path computation must be a pure function of (cacheRoot, providerId).
        // Pass an explicit cacheRoot so the test does not rely on env state.
        val root = Paths.get("/tmp/xdg-cache")
        val resolved = SyncEngine.hydrationCacheRoot(root, "internxt")
        assertEquals(Paths.get("/tmp/xdg-cache/unidrive/hydration/internxt"), resolved)
    }

    @Test
    fun `hydrationCacheRoot empty providerId falls back to default subdirectory`() {
        // Mirrors SyncEngine.resolveCachePath: blank providerId resolves under "default".
        val root = Paths.get("/tmp/xdg-cache")
        val resolved = SyncEngine.hydrationCacheRoot(root, "")
        assertEquals(Paths.get("/tmp/xdg-cache/unidrive/hydration/default"), resolved)
    }

    // ── archive#135: the cache root shares the socket's canonical disk name ─────────

    @Test
    fun `hydrationCacheRoot uses the canonical disk name for long profile names`() {
        val longName = "a".repeat(100)
        val root = Paths.get("/tmp/xdg-cache")

        val resolved = SyncEngine.hydrationCacheRoot(root, longName)

        val canonical = IpcServer.canonicalDiskName(longName)
        assertEquals(
            Paths.get("/tmp/xdg-cache/unidrive/hydration/$canonical"),
            resolved,
            "the cache root derives from the same canonical the socket name uses",
        )
        assertFalse(resolved.toString().contains(longName), "the verbatim long name is not used")
    }

    @Test
    fun `canonicalDiskName is verbatim for short names and the hashed form for long ones`() {
        assertEquals("short", IpcServer.canonicalDiskName("short"))
        val long = IpcServer.canonicalDiskName("a".repeat(100))
        assertEquals(8, long.length, "long names hash to the 8-hex truncation: $long")
        assertTrue(long.all { it.isDigit() || it in 'a'..'f' }, "the truncation is hex: $long")
        assertEquals(long, IpcServer.canonicalDiskName("a".repeat(100)), "stable across calls")
    }

    @Test
    fun `migrates an existing long profile cache before using the canonical directory`() {
        val root = TestScratch.directory("ud-cache-migration")
        val key = "long-profile-" + "x".repeat(90)
        val legacy = root.resolve("unidrive/hydration/$key")
        Files.createDirectories(legacy)
        Files.writeString(legacy.resolve("pending-upload.txt"), "keep me")

        org.krost.unidrive.sync.SyncEngine.migrateLegacyHydrationCacheRoot(root, key)

        val canonical = org.krost.unidrive.sync.SyncEngine.hydrationCacheRoot(root, key)
        assertEquals("keep me", Files.readString(canonical.resolve("pending-upload.txt")))
        assertFalse(Files.exists(legacy), "the legacy directory was moved, not abandoned")
    }

    @Test
    fun `supervisor propagates child exit code`() {
        // Use /bin/false (always exits 1) and /bin/true (always exits 0) — POSIX
        // canonical "tiny supervised child" stand-ins. No need to actually mount.
        val falseBinary = Paths.get("/bin/false")
        if (!Files.exists(falseBinary)) return // skip on exotic distros

        val exit = MountCommand.superviseProcess(listOf(falseBinary.toString()))
        assertEquals(1, exit)
    }

    @Test
    fun `supervisor propagates child success exit code`() {
        val trueBinary = Paths.get("/bin/true")
        if (!Files.exists(trueBinary)) return

        val exit = MountCommand.superviseProcess(listOf(trueBinary.toString()))
        assertEquals(0, exit)
    }

    @Test
    fun `binary not found returns EX_CONFIG exit code 78`() {
        val missing = Paths.get("/nonexistent/path/that/should/not/exist/unidrive-mount")
        val exit = MountCommand.checkBinaryExists(missing)
        assertEquals(78, exit)
    }

    /** Writes [path] and, where the filesystem understands POSIX bits, makes it executable. */
    private fun executableFile(path: Path): Path {
        path.parent.toFile().mkdirs()
        Files.write(path, byteArrayOf(1))
        if (Files.getFileStore(path).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView::class.java)) {
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        return path
    }

    @Test
    fun `the co-daemon search takes per-user before system-wide and each when it is the only one`() {
        val dir = TestScratch.directory("mount-bin-search")
        try {
            val perUser = dir.resolve("home").resolve("unidrive-mount")
            val systemWide = dir.resolve("system").resolve("unidrive-mount")
            val locations = listOf(perUser, systemWide)
            assertEquals(null, MountCommand.chooseBinary(null, locations), "nothing installed: no choice")
            executableFile(systemWide)
            assertEquals(systemWide, MountCommand.chooseBinary(null, locations), "system-wide only")
            executableFile(perUser)
            assertEquals(perUser, MountCommand.chooseBinary(null, locations), "per-user wins when both are present")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a non-executable per-user file is skipped in favour of the system-wide one`() {
        val dir = TestScratch.directory("mount-bin-skips")
        try {
            val perUser = dir.resolve("home").resolve("unidrive-mount")
            val systemWide = executableFile(dir.resolve("system").resolve("unidrive-mount"))
            Files.createDirectories(perUser.parent)
            Files.write(perUser, byteArrayOf(1))
            if (!Files.getFileStore(perUser).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView::class.java)) {
                return // on Windows a plain file answers isExecutable; the skip is POSIX-only behaviour
            }
            Files.setPosixFilePermissions(perUser, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
            assertEquals(
                systemWide,
                MountCommand.chooseBinary(null, listOf(perUser, systemWide)),
                "the non-executable file is skipped",
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `an explicit UNIDRIVE_MOUNT_BIN wins without falling back, the missing-file message names it`() {
        val dir = TestScratch.directory("mount-bin-env")
        try {
            val perUser = executableFile(dir.resolve("home").resolve("unidrive-mount"))
            val systemWide = dir.resolve("system").resolve("unidrive-mount")
            val missing = dir.resolve("elsewhere").resolve("unidrive-mount")
            assertEquals(
                missing,
                MountCommand.chooseBinary(missing.toString(), listOf(perUser, systemWide)),
                "the explicit path is returned as-is, never swapped for an installed one",
            )
            val message = MountCommand.binaryMissingMessage(missing.toString(), listOf(perUser, systemWide))
            assertTrue(missing.toString() in message, "the message names the refused path: $message")
            assertTrue("UNIDRIVE_MOUNT_BIN" in message, "the message names the variable: $message")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `an empty UNIDRIVE_MOUNT_BIN counts as unset and the search runs`() {
        val dir = TestScratch.directory("mount-bin-empty")
        try {
            val perUser = executableFile(dir.resolve("home").resolve("unidrive-mount"))
            assertEquals(perUser, MountCommand.chooseBinary("", listOf(perUser)), "empty value: search, not Paths.get(\"\")")
            assertEquals(perUser, MountCommand.chooseBinary("  ", listOf(perUser)), "blank value: search")
            assertTrue("tried" in MountCommand.binaryMissingMessage("", listOf(perUser)), "message lists the search")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `with nothing installed the not-found message names every location tried`() {
        val locations = MountCommand.searchLocations()
        assertEquals(2, locations.size, "per-user first, then system-wide: $locations")
        val message = MountCommand.binaryMissingMessage(null, locations)
        locations.forEach { location -> assertTrue(location.toString() in message, "$location must be named: $message") }
    }

    @Test
    fun `binary present returns 0`() {
        // archive#239: any existing file qualifies (checkBinaryExists accepts isExecutable OR exists).
        // The prior `/bin/sh` hardcode failed on Windows; use a temp file so the test is OS-agnostic.
        val present = TestScratch.file("unidrive-mount-present", ".bin")
        try {
            assertEquals(0, MountCommand.checkBinaryExists(present))
        } finally {
            Files.deleteIfExists(present)
        }
    }

    @Test
    fun `supervisor SIGTERM forwarding terminates long-running child within timeout`() {
        // Spawn a long-running /bin/sleep, send SIGTERM via Process.destroy,
        // assert the child exits within the 10s waitFor budget.
        val sleepBinary = Paths.get("/bin/sleep")
        if (!Files.exists(sleepBinary)) return

        val pb = ProcessBuilder(sleepBinary.toString(), "30")
            .redirectErrorStream(true)
        val proc = pb.start()
        val started = System.currentTimeMillis()
        // Process.destroy() sends SIGTERM on Unix per the JDK contract.
        val exit = MountCommand.sendSigtermAndWait(proc, timeoutMillis = 10_000)
        val elapsed = System.currentTimeMillis() - started

        assertTrue(elapsed < 10_000, "sleep child should not have outlived the 10s SIGTERM budget; elapsed=$elapsed")
        // Convention: 128 + SIGTERM(15) = 143 on POSIX; some shells normalise to 130/137 etc.
        // Accept any non-zero exit OR a successful destroy (return any int).
        assertTrue(exit != Int.MIN_VALUE, "supervisor must return a real exit code, got sentinel")
    }

    @Test
    fun `co_daemon_log_level_defaults_to_info_when_the_operator_set_none`() {
        val env = mutableMapOf("PATH" to "/usr/bin")
        MountCommand.applyDefaultCoDaemonLogLevel(env)
        assertEquals("info", env["RUST_LOG"])
    }

    @Test
    fun `co_daemon_log_level_keeps_the_operators_choice`() {
        val env = mutableMapOf("RUST_LOG" to "unidrive_mount=debug")
        MountCommand.applyDefaultCoDaemonLogLevel(env)
        assertEquals("unidrive_mount=debug", env["RUST_LOG"])
    }

    @Test
    fun `co_daemon_log_level_replaces_a_blank_value`() {
        val env = mutableMapOf("RUST_LOG" to " ")
        MountCommand.applyDefaultCoDaemonLogLevel(env)
        assertEquals("info", env["RUST_LOG"])
    }

    @Test
    fun `exit_message_does_not_claim_the_daemon_is_down_when_it_answers`() {
        val msg = MountCommand.coDaemonExitMessage(1, "p1", MountCommand.DaemonStatus.ANSWERING)
        assertFalse(msg.contains("not running"), msg)
        assertTrue(msg.contains("code 1") && msg.contains("running and answering"), msg)
    }

    @Test
    fun `exit_message_says_not_running_and_how_to_start_only_when_the_socket_is_missing`() {
        val msg = MountCommand.coDaemonExitMessage(1, "p1", MountCommand.DaemonStatus.NOT_RUNNING)
        assertTrue(msg.contains("is not running") && msg.contains("unidrive -p p1 daemon run"), msg)
    }

    @Test
    fun `exit_message_names_a_live_holder_instead_of_claiming_the_daemon_is_not_running`() {
        val msg = MountCommand.coDaemonExitMessage(1, "p1", MountCommand.DaemonStatus.NOT_RUNNING, holderPid = 4242L)
        assertFalse(msg.contains("is not running"), msg)
        assertTrue(msg.contains("pid 4242") && msg.contains("starting or stopping"), msg)
    }

    @Test
    fun `exit_message_for_a_socket_that_does_not_answer_names_starting_and_stale_not_down`() {
        val msg = MountCommand.coDaemonExitMessage(1, "p1", MountCommand.DaemonStatus.SOCKET_NOT_ANSWERING)
        assertFalse(msg.contains("is not running"), msg)
        assertTrue(msg.contains("still be starting") && msg.contains("stale"), msg)
    }

    @Test
    fun `an_answering_daemon_is_status_answering_whatever_the_socket_file_says`() {
        assertEquals(MountCommand.DaemonStatus.ANSWERING, MountCommand.resolveDaemonStatus(answers = true, socketExists = true))
        assertEquals(MountCommand.DaemonStatus.ANSWERING, MountCommand.resolveDaemonStatus(answers = true, socketExists = false))
    }

    @Test
    fun `only_a_missing_socket_reads_as_not_running_and_a_present_silent_one_as_not_answering`() {
        assertEquals(MountCommand.DaemonStatus.SOCKET_NOT_ANSWERING, MountCommand.resolveDaemonStatus(answers = false, socketExists = true))
        assertEquals(MountCommand.DaemonStatus.NOT_RUNNING, MountCommand.resolveDaemonStatus(answers = false, socketExists = false))
    }

    // ── the real `unidrive mount`: the run ends in System.exit, which no in-process test survives ────────────

    private class MountRun(val profile: String, val exit: Int, val output: String, val coDaemonStarted: Boolean)

    private val mountRuns = java.util.concurrent.atomic.AtomicInteger()

    /**
     * One `unidrive mount` from the shaded jar, as a unit runs it: its home, cache, data and diagnostics are inside
     * the scratch and none of this shell's unidrive settings reach it. The co-daemon is a stand-in that only records
     * that it was started and exits 0, so the mount's exit code is the front-end's own. The daemon is started for
     * real whenever nothing answers for the profile. [section] is the profile's body in config.toml; `{root}` and
     * `{remote}` name two scratch folders. [close] ends the mount and whatever it started.
     */
    private class MountFromJar(
        val profile: String,
        val scratch: Path,
        val configDir: Path,
    ) : AutoCloseable {
        private val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        private var process: Process? = null
        private var reader: Thread? = null

        val output: String get() = lines.joinToString("\n", postfix = "\n")
        val coDaemonStarted: Boolean get() = Files.exists(scratch.resolve("co-daemon.started"))

        /** A token as a Linux sign-in keeps it, in the Secret Service: every read of it asks `secret-tool`. */
        fun tokenKeptInTheKeyring() {
            Files.createDirectories(configDir.resolve(profile))
            Files.writeString(
                configDir.resolve(profile).resolve("token.json"),
                "unidrive-secret-service-v1:11111111-2222-3333-4444-555555555555",
            )
        }

        /** A `secret-tool` first on the mount's PATH that reaches no store, as with a locked keyring. [secretToolAsks] counts its calls. */
        fun keyringNobodyCanAsk() {
            val bin = Files.createDirectories(scratch.resolve("bin"))
            val asks = scratch.resolve("secret-tool.asked")
            val tool = bin.resolve("secret-tool")
            Files.writeString(tool, "#!/bin/sh\necho asked >> \"$asks\"\necho 'locked or no session' >&2\nexit 1\n")
            Files.setPosixFilePermissions(tool, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        }

        val secretToolAsks: Int get() = if (Files.exists(scratch.resolve("secret-tool.asked"))) Files.readAllLines(scratch.resolve("secret-tool.asked")).size else 0

        /** The folder the mount is told to keep its profile's socket in: owner-only, as the mount insists. */
        fun socketFolder(): Path =
            Files.createDirectories(scratch.resolve("ipc")).also {
                Files.setPosixFilePermissions(it, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
            }

        fun start(env: Map<String, String> = emptyMap()): MountFromJar {
            val home = Files.createDirectories(scratch.resolve("home"))
            val builder =
                ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED",
                    "-Djava.io.tmpdir=${Files.createDirectories(scratch.resolve("tmp"))}",
                    "-Duser.home=$home",
                    "-jar",
                    System.getProperty("unidrive.runtime.test.jar"),
                    "-c",
                    configDir.toString(),
                    "-p",
                    profile,
                    "mount",
                    scratch.resolve("mnt").toString(),
                ).redirectErrorStream(true)
            val childEnv = builder.environment()
            childEnv.keys.removeIf { it.startsWith("UNIDRIVE_") || it.startsWith("XDG_") }
            childEnv["PATH"] = scratch.resolve("bin").toString() + java.io.File.pathSeparator + childEnv["PATH"]
            childEnv["HOME"] = home.toString()
            childEnv["XDG_CACHE_HOME"] = Files.createDirectories(scratch.resolve("cache")).toString()
            childEnv["XDG_DATA_HOME"] = Files.createDirectories(scratch.resolve("data")).toString()
            childEnv["UNIDRIVE_DIAG_DIR"] = Files.createDirectories(scratch.resolve("diag")).toString()
            childEnv["UNIDRIVE_MOUNT_BIN"] = scratch.resolve("unidrive-mount").toString()
            childEnv.putAll(env)
            val started = builder.start()
            process = started
            reader = Thread.ofVirtual().start { started.inputStream.bufferedReader().useLines { it.forEach(lines::add) } }
            return this
        }

        /** Waits up to [timeoutMs] for a line holding [part]; answers whether one was printed by then. */
        fun awaitLine(
            part: String,
            timeoutMs: Long,
        ): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline && lines.none { part in it }) Thread.sleep(50)
            return lines.any { part in it }
        }

        val alive: Boolean get() = process?.isAlive == true

        /** Lets the mount end by itself and answers what it came to. */
        fun awaitEnd(): MountRun {
            val started = process!!
            assertTrue(started.waitFor(90, java.util.concurrent.TimeUnit.SECONDS), "the mount ended:\n$output")
            reader!!.join(10_000)
            return MountRun(profile, started.exitValue(), output, coDaemonStarted)
        }

        override fun close() {
            process?.let { it.destroyForcibly() }
            // A daemon the mount started (one waiting for the keyring does) must not outlive the scratch it runs on.
            ProcessHandle.allProcesses()
                .filter { p -> runCatching { p.info().commandLine().orElse("").contains(scratch.toString()) }.getOrDefault(false) }
                .forEach { it.destroyForcibly() }
            scratch.toFile().deleteRecursively()
        }
    }

    private fun mountFromJar(section: String): MountFromJar {
        assumeTrue("Linux: the stand-in co-daemon is a shell script", Files.isExecutable(Path.of("/bin/sh")))
        val scratch = TestScratch.directory(Path.of("/tmp"), "udmount")
        val profile = "m${ProcessHandle.current().pid()}${mountRuns.incrementAndGet()}"
        val configDir = Files.createDirectories(scratch.resolve("config"))
        val root = Files.createDirectories(scratch.resolve("root"))
        val remote = Files.createDirectories(scratch.resolve("remote"))
        val coDaemon = scratch.resolve("unidrive-mount")
        Files.writeString(coDaemon, "#!/bin/sh\nprintf started > \"${scratch.resolve("co-daemon.started")}\"\nexit 0\n")
        Files.setPosixFilePermissions(coDaemon, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.writeString(
            configDir.resolve("config.toml"),
            "[general]\ndefault_profile = \"$profile\"\n\n[providers.$profile]\n" +
                section.replace("{root}", root.toString()).replace("{remote}", remote.toString()) + "\n",
        )
        return MountFromJar(profile, scratch, configDir)
    }

    private val oneDriveSection = "type = \"onedrive\"\nmode = \"mount\"\n"

    // A daemon that refused for good (exit 78; here: the profile is not signed in) ends the mount with that code, the
    // one the mount unit lists under SuccessExitStatus, so the unit goes inactive instead of restart-looping. The
    // co-daemon, which would only retry a socket that never binds, is not started over it. If this test is removed or
    // loosened, the unit loops again on every expired sign-in.
    @Test
    fun `a daemon that refused to start with exit 78 makes mount exit 78, so the unit's SuccessExitStatus ends the restart loop`() {
        mountFromJar(oneDriveSection).use { mount ->
            val run = mount.start().awaitEnd()

            assertEquals(78, run.exit, "the mount ends with the daemon's refusal:\n${run.output}")
            assertFalse(run.coDaemonStarted, "the co-daemon is not started over a refused daemon:\n${run.output}")
            val lastLine = run.output.trim().lines().last()
            assertTrue("Sign in again: unidrive -p ${run.profile} auth" in lastLine, "the daemon's remedy ends the output:\n${run.output}")
        }
    }

    // Only the refusal for good ends the mount there. A daemon that ended with any other code leaves the mount on its
    // co-daemon, whose own exit speaks, as before. UNIDRIVE_XMX lands on the spawned daemon's command line: a heap
    // size the JVM rejects ends it at once with 1.
    @Test
    fun `a daemon that ended with another code leaves the mount on its co-daemon`() {
        mountFromJar("type = \"localfs\"\nmode = \"mount\"\nsync_root = \"{root}\"\nroot_path = \"{remote}\"").use { mount ->
            val run = mount.start(env = mapOf("UNIDRIVE_XMX" to "not-a-size")).awaitEnd()

            assertTrue("exited at once (exit code 1)" in run.output, run.output)
            assertTrue(run.coDaemonStarted, "the co-daemon is started:\n${run.output}")
            assertEquals(0, run.exit, "the mount ends with the co-daemon's code:\n${run.output}")
        }
    }

    // The mount takes no credential reading of its own: whether the start waits for the keyring is the daemon's word,
    // read in its start log. A daemon that already serves the profile is mounted as it stands: nothing is read (a
    // read can sit on a locked keyring for seconds) and no keyring wait is announced that is not going on.
    @Test
    fun `a mount whose daemon already serves reads no credential and announces no keyring wait`() {
        mountFromJar(oneDriveSection).use { mount ->
            mount.tokenKeptInTheKeyring()
            mount.keyringNobodyCanAsk()
            // A daemon of the profile that answers the status probe, on the socket the mount is sent to.
            val socketFolder = mount.socketFolder()
            val daemon = IpcServer(socketFolder.resolve("unidrive-${mount.profile}.sock"), auth = IpcAuth.issue(mount.configDir.resolve(mount.profile), mount.profile, "test-engine"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            daemon.registerHandler("daemon.status") { _, _ -> """{"ok":true,"protocol_version":1}""" }
            try {
                daemon.start(scope)
                val run = mount.start(env = mapOf("UNIDRIVE_IPC_DIR" to socketFolder.toString())).awaitEnd()

                assertEquals(0, mount.secretToolAsks, "no credential was read:\n${run.output}")
                assertFalse("keyring" in run.output, "no wait is announced:\n${run.output}")
                assertFalse("starting it" in run.output, "nothing is started over a serving daemon:\n${run.output}")
                assertTrue(run.coDaemonStarted, "the mount goes on to its co-daemon:\n${run.output}")
                assertEquals(0, run.exit, run.output)
            } finally {
                daemon.close()
                scope.cancel()
            }
        }
    }

    // A boot with the keyring still locked: the daemon's start sits in its own keyring wait. The mount used to give
    // up on that daemon after 60 s, and its unit killed the waiting daemon and began again, six times (#1449). The real
    // command here starts the daemon, sees it wait for the keyring, and says it waits with it for the daemon's whole
    // budget. The line carries the length the mount handed to the spawner, so a mount that hands it the 60 s, or no
    // keyring wait at all, fails here; DaemonAutospawnTest holds that the spawner waits as long as the line says.
    @Test
    fun `a mount whose daemon waits for the keyring waits with it for the daemon's whole budget`() {
        mountFromJar(oneDriveSection).use { mount ->
            mount.tokenKeptInTheKeyring()
            mount.keyringNobodyCanAsk()
            mount.start()

            assertTrue(
                mount.awaitLine(
                    "unidrive: the daemon for profile '${mount.profile}' is waiting for the user keyring; " +
                        "waiting up to ${KEYRING_WAIT_BUDGET_MS / 60_000} min with it ...",
                    60_000,
                ),
                "one line says what the mount waits for, and how long:\n${mount.output}",
            )
            assertTrue(mount.secretToolAsks > 0, "the daemon's start asked the keyring, which did not answer")
            assertTrue(mount.alive, "the mount is still waiting for its daemon:\n${mount.output}")
            assertFalse("did not come up" in mount.output, "the mount did not give up on the daemon:\n${mount.output}")
            assertFalse(mount.coDaemonStarted, "the co-daemon is not started over a daemon still coming up")
        }
    }

    // ── the daemon step on its own: what the mount does with the spawner's answer ────

    // A daemon that refused for good ends the mount with the daemon's own code: the mount unit lists 78 under
    // SuccessExitStatus, so the unit goes inactive instead of restart-looping. If this is removed or loosened, a mount
    // whose sign-in expired loops again until the start limit.
    @Test
    fun `the daemon step hands a refused daemon's 78 to the mount as its own exit code`() {
        assertEquals(78, MountCommand.daemonStepExit(78))
    }

    // Only 78. A daemon that ended with any other code — 75, the keyring still locked after its wait, which the unit
    // restarts on — leaves the mount to its co-daemon, whose own error speaks, as before.
    @Test
    fun `a daemon that ended with any code but 78 never ends the mount at the daemon step`() {
        for (code in listOf(null, 75, 1, 65)) {
            assertNull(MountCommand.daemonStepExit(code), "exit $code")
        }
    }
}
