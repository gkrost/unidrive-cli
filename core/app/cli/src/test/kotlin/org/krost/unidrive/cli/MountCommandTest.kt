package org.krost.unidrive.cli

import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.testing.TestScratch
import org.junit.Assume.assumeTrue
import picocli.CommandLine
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
     * `unidrive mount` from the shaded jar over a scratch home. The daemon is spawned for real; the co-daemon is a
     * stand-in that only records that it was started and exits 0, so the mount's exit code is the front-end's own.
     * [section] is the profile's body in config.toml; `{root}` and `{remote}` name two scratch folders.
     */
    private fun mountFromJar(
        section: String,
        env: Map<String, String> = emptyMap(),
    ): MountRun {
        assumeTrue("Linux: the stand-in co-daemon is a shell script", Files.isExecutable(Path.of("/bin/sh")))
        val scratch = TestScratch.directory(Path.of("/tmp"), "udmount")
        val profile = "m${ProcessHandle.current().pid()}${mountRuns.incrementAndGet()}"
        val configDir = Files.createDirectories(scratch.resolve("config"))
        val root = Files.createDirectories(scratch.resolve("root"))
        val remote = Files.createDirectories(scratch.resolve("remote"))
        val home = Files.createDirectories(scratch.resolve("home"))
        val tmp = Files.createDirectories(scratch.resolve("tmp"))
        val marker = scratch.resolve("co-daemon.started")
        val coDaemon = scratch.resolve("unidrive-mount")
        Files.writeString(coDaemon, "#!/bin/sh\nprintf started > \"$marker\"\nexit 0\n")
        Files.setPosixFilePermissions(coDaemon, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        try {
            Files.writeString(
                configDir.resolve("config.toml"),
                "[general]\ndefault_profile = \"$profile\"\n\n[providers.$profile]\n" + section.replace("{root}", root.toString()).replace("{remote}", remote.toString()) + "\n",
            )
            val builder =
                ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED",
                    "-Djava.io.tmpdir=$tmp",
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
            // Nothing of this shell's unidrive settings reaches the child: the scratch is its whole install.
            val childEnv = builder.environment()
            childEnv.keys.removeIf { it.startsWith("UNIDRIVE_") || it.startsWith("XDG_") }
            childEnv["HOME"] = home.toString()
            childEnv["XDG_CACHE_HOME"] = Files.createDirectories(scratch.resolve("cache")).toString()
            childEnv["XDG_DATA_HOME"] = Files.createDirectories(scratch.resolve("data")).toString()
            childEnv["UNIDRIVE_DIAG_DIR"] = Files.createDirectories(scratch.resolve("diag")).toString()
            childEnv["UNIDRIVE_MOUNT_BIN"] = coDaemon.toString()
            childEnv.putAll(env)
            val process = builder.start()
            try {
                assertTrue(process.waitFor(90, java.util.concurrent.TimeUnit.SECONDS), "the mount ended")
                val output = process.inputStream.bufferedReader().readText()
                return MountRun(profile, process.exitValue(), output, Files.exists(marker))
            } finally {
                process.destroyForcibly()
            }
        } finally {
            // A daemon the start left behind (a refused start leaves none) must not outlive the scratch it runs on.
            ProcessHandle.allProcesses()
                .filter { p -> runCatching { p.info().commandLine().orElse("").contains(scratch.toString()) }.getOrDefault(false) }
                .forEach { it.destroyForcibly() }
            scratch.toFile().deleteRecursively()
        }
    }

    // A daemon that refused for good (exit 78; here: the profile is not signed in) ends the mount with that code, the
    // one the mount unit lists under SuccessExitStatus, so the unit goes inactive instead of restart-looping. The
    // co-daemon, which would only retry a socket that never binds, is not started over it. If this test is removed or
    // loosened, the unit loops again on every expired sign-in.
    @Test
    fun `a daemon that refused to start with exit 78 makes mount exit 78, so the unit's SuccessExitStatus ends the restart loop`() {
        val run = mountFromJar("type = \"onedrive\"\nmode = \"mount\"")

        assertEquals(78, run.exit, "the mount ends with the daemon's refusal:\n${run.output}")
        assertFalse(run.coDaemonStarted, "the co-daemon is not started over a refused daemon:\n${run.output}")
        val lastLine = run.output.trim().lines().last()
        assertTrue("Sign in again: unidrive -p ${run.profile} auth" in lastLine, "the daemon's remedy ends the output:\n${run.output}")
    }

    // Only the refusal for good ends the mount there. A daemon that ended with any other code leaves the mount on its
    // co-daemon, whose own exit speaks, as before. UNIDRIVE_XMX lands on the spawned daemon's command line: a heap
    // size the JVM rejects ends it at once with 1.
    @Test
    fun `a daemon that ended with another code leaves the mount on its co-daemon`() {
        val run =
            mountFromJar(
                "type = \"localfs\"\nmode = \"mount\"\nsync_root = \"{root}\"\nroot_path = \"{remote}\"",
                env = mapOf("UNIDRIVE_XMX" to "not-a-size"),
            )

        assertTrue("exited at once (exit code 1)" in run.output, run.output)
        assertTrue(run.coDaemonStarted, "the co-daemon is started:\n${run.output}")
        assertEquals(0, run.exit, "the mount ends with the co-daemon's code:\n${run.output}")
    }

    // ── the daemon step on its own: what the mount asks the spawner to wait, and what it does with the answer ────

    private fun silentErr() = java.io.PrintStream(java.io.ByteArrayOutputStream(), true)

    // A locked user keyring has the daemon start wait for it, up to its own budget and one last look. The mount's
    // default 60 s cut that wait short, the mount unit killed the waiting daemon and started again, six times.
    @Test
    fun `a daemon waiting for the keyring is given the keyring wait, not 60 s`() {
        var waitMs: Long? = null
        val exit =
            MountCommand.daemonSpawnStep(
                profileName = "p",
                keyringUnavailable = true,
                ensure = {
                    waitMs = it
                    null
                },
                err = silentErr(),
            )
        assertEquals(KEYRING_WAIT_BUDGET_MS + KEYRING_WAIT_INTERVAL_MS, waitMs, "the mount waits as long as the daemon may")
        assertNull(exit, "a daemon that came up is mounted")
    }

    // The longer wait is the keyring's alone: any other slow start keeps the 60 s, and says nothing about a keyring.
    @Test
    fun `a slow start that is not the keyring keeps the 60 s wait`() {
        var waitMs: Long? = null
        val err = java.io.ByteArrayOutputStream()
        MountCommand.daemonSpawnStep(
            profileName = "p",
            keyringUnavailable = false,
            ensure = {
                waitMs = it
                null
            },
            err = java.io.PrintStream(err, true),
        )
        assertEquals(DaemonAutospawn.DEFAULT_WAIT_TIMEOUT_MS, waitMs)
        assertEquals("", err.toString(), "no line claims a keyring wait that is not going on")
    }

    // The wait is silent for minutes: one line says why, before it starts.
    @Test
    fun `a locked keyring is announced in one stderr line naming the profile`() {
        val err = java.io.ByteArrayOutputStream()
        MountCommand.daemonSpawnStep(profileName = "work", keyringUnavailable = true, ensure = { null }, err = java.io.PrintStream(err, true))
        assertEquals(
            "unidrive mount: waiting up to ${KEYRING_WAIT_BUDGET_MS / 60_000} min for the user keyring (profile 'work'); " +
                "the daemon start is waiting with it\n",
            err.toString(),
        )
    }

    // A daemon that refused for good ends the mount with the daemon's own code: the mount unit lists 78 under
    // SuccessExitStatus, so the unit goes inactive instead of restart-looping. If this is removed or loosened, a mount
    // whose sign-in expired loops again until the start limit.
    @Test
    fun `the daemon step hands a refused daemon's 78 to the mount as its own exit code`() {
        assertEquals(
            78,
            MountCommand.daemonSpawnStep(profileName = "p", keyringUnavailable = false, ensure = { 78 }, err = silentErr()),
        )
    }

    // Only 78. A daemon that ended with any other code — 75, the keyring still locked after its wait, which the unit
    // restarts on — leaves the mount to its co-daemon, whose own error speaks, as before.
    @Test
    fun `a daemon that ended with any code but 78 never ends the mount at the daemon step`() {
        for (code in listOf(75, 1, 65)) {
            assertNull(
                MountCommand.daemonSpawnStep(profileName = "p", keyringUnavailable = false, ensure = { code }, err = silentErr()),
                "exit $code",
            )
        }
    }

    // The mount's own reading of the keyring must leave the vault out. A profile whose credentials live in a vault
    // nobody can unlock here starts locked and is still mounted; with the vault in the reading, the mount itself
    // would end with the vault's refusal (78) before any daemon starts.
    @Test
    fun `a profile that starts locked is not refused by the mount's keyring check`() {
        assumeTrue("the profile's keys must come from the vault, not from the environment", System.getenv("AWS_ACCESS_KEY_ID") == null && System.getenv("AWS_SECRET_ACCESS_KEY") == null)
        val dir = TestScratch.directory("mount-locked-start")
        val local = Files.createDirectories(dir.resolve("local"))
        Files.writeString(
            dir.resolve("config.toml"),
            """
            [general]
            default_profile = "locked"

            [providers.locked]
            type = "s3"
            mode = "mount"
            bucket = "b"
            sync_root = "${local.toString().replace('\\', '/')}"
            """.trimIndent() + "\n",
        )
        Vault(dir.resolve("vault.enc")).write(
            "mount-locked-pass".toCharArray(),
            mapOf("locked" to mapOf("access_key_id" to "synthetic-key", "secret_access_key" to "synthetic-secret")),
        )
        var consoleReads = 0
        // Counted per passphrase-chain run: a vault read is one, so the mount's reading must not add to it.
        var resolutions = 0
        val main =
            Main().apply {
                configDir = dir.toString()
                provider = "locked"
                nonInteractive = true
                passphraseSourcesFactory = {
                    resolutions++
                    PassphraseSources(env = { null }, consolePresent = { false }, consoleRead = { consoleReads++; null })
                }
            }
        val profile = main.resolveCurrentProfile()
        try {
            // The fixture is what it claims: the profile depends on the vault, and its daemon start is a locked one.
            val refused = assertFailsWith<LifecycleError> { main.checkCredentialHealth(profile, dir) }
            assertEquals("vault_passphrase_required", refused.token)
            assertIs<DaemonVaultStart.Locked>(main.resolveDaemonVaultStart(profile, main.rawGeneral()))

            val before = resolutions
            assertFalse(MountCommand.startWaitsForKeyring(main, profile), "a locked vault is no reason to wait for the keyring")
            assertEquals(before, resolutions, "the mount's reading never went for the vault's passphrase")
            assertEquals(0, consoleReads, "nobody was asked for a passphrase")
        } finally {
            CredentialSeal.clear()
        }
    }
}
