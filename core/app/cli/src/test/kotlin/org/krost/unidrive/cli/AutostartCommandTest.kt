package org.krost.unidrive.cli

import org.krost.unidrive.sync.ProfileMode
import kotlin.test.Test
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.testing.TestScratch
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutostartCommandTest {
    @Test
    fun `mount profile starts daemon with its profile and config directory`() {
        assertEquals(
            listOf("--config-dir", "/tmp/unidrive-config", "--provider", "work", "--verbose", "daemon", "run"),
            autostartArguments(ProfileMode.MOUNT, "work", "/tmp/unidrive-config", verbose = true),
        )
    }

    @Test
    fun `mirror profile starts continuous sync without inventing a profile config directory`() {
        assertEquals(
            listOf("--provider", "personal", "sync", "--watch"),
            autostartArguments(ProfileMode.MIRROR, "personal", configDir = null, verbose = false),
        )
    }

    private fun withScratchLock(body: (Path) -> Unit) {
        val lockFile = TestScratch.file("autostart-held", ".lock")
        try {
            body(lockFile)
        } finally {
            Files.deleteIfExists(lockFile)
            Files.deleteIfExists(lockFile.resolveSibling("${lockFile.fileName}.pid"))
        }
    }

    @Test
    fun `autostart sees a live sync --watch holder of the profile and names it`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            val holder = assertNotNull(liveProfileHolder(lockFile) { cli("-p", "p", "sync", "--watch") })
            assertEquals(ProcessLock.Mode.SYNC, holder.mode)
            val line = alreadyServedLine("p", holder)
            assertTrue(line.contains("'p'") && line.contains("`unidrive sync --watch`") && line.contains("PID ${holder.pid}"), line)
            assertTrue(!line.contains("\n"), "a single line")
        } finally {
            held.unlock()
        }
    }

    // #1529 review: every one-shot that takes the profile lock stamps SYNC too. Taking one for a serving watcher made
    // autostart exit 0 while it ran, and nothing served the profile once it ended.
    @Test
    fun `a one-shot holder of the sync lock does not serve the profile`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            val oneShots = listOf(listOf("sync"), listOf("get", "/x"), listOf("free", "/x"), listOf("pin", "x/*"), listOf("unpin", "x/*"), listOf("auth"), listOf("sweep"), listOf("pending"))
            for (verb in oneShots) {
                assertNull(liveProfileHolder(lockFile) { cli("-p", "p", *verb.toTypedArray()) }, "a one-shot `${verb.joinToString(" ")}` serves nothing")
            }
        } finally {
            held.unlock()
        }
    }

    @Test
    fun `a sync holder started with -w or by autostart serves the profile`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            for (args in listOf(cli("sync", "-w"), cli("autostart"), cli("-p", "p", "autostart"))) {
                assertNotNull(liveProfileHolder(lockFile) { args }, "served by: $args")
            }
        } finally {
            held.unlock()
        }
    }

    @Test
    fun `a profile named after a long-running verb does not make a one-shot holder serve`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            assertNull(liveProfileHolder(lockFile) { cli("-p", "autostart", "get", "/x") })
        } finally {
            held.unlock()
        }
    }

    @Test
    fun `a sync holder whose command line cannot be read or parsed does not serve the profile`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            assertNull(liveProfileHolder(lockFile) { null }, "arguments withheld by the platform")
            assertNull(liveProfileHolder(lockFile) { listOf("-cp", "x.jar", "some.other.Main", "sync", "--watch") }, "not a unidrive command line")
            assertNull(liveProfileHolder(lockFile) { cli("--no-such-option", "sync", "--watch") }, "a command line this build cannot parse")
        } finally {
            held.unlock()
        }
    }

    @Test
    fun `a daemon holder serves the profile whatever its command line`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.DAEMON))
            assertNotNull(liveProfileHolder(lockFile) { null })
        } finally {
            held.unlock()
        }
    }

    @Test
    fun `autostart sees a live daemon holder of the profile and names it`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.DAEMON))
            val holder = assertNotNull(liveProfileHolder(lockFile))
            assertEquals(ProcessLock.Mode.DAEMON, holder.mode)
            assertTrue(alreadyServedLine("p", holder).contains("`unidrive daemon`"))
        } finally {
            held.unlock()
        }
    }

    @Test
    fun `autostart goes on over a stale lock whose holder is dead`() = withScratchLock { lockFile ->
        Files.writeString(lockFile, "")
        Files.writeString(lockFile.resolveSibling("${lockFile.fileName}.pid"), "999999999 daemon\n")
        assertNull(liveProfileHolder(lockFile), "no OS lock is held: the takeover path stays as it was")
    }

    @Test
    fun `autostart goes on when no lock file exists`() = withScratchLock { lockFile ->
        Files.deleteIfExists(lockFile)
        assertNull(liveProfileHolder(lockFile))
    }

    @Test
    fun `autostart does not treat a held lock of unreadable identity as a served profile`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            Files.deleteIfExists(lockFile.resolveSibling("${lockFile.fileName}.pid"))
            assertNull(liveProfileHolder(lockFile), "unknown holder: fall through to the existing lock failure (exit 1)")
        } finally {
            held.unlock()
        }
    }

    private class Ran(val exit: Int, val out: String, val err: String)

    /** Runs `autostart` through the CLI jar against a scratch config whose default profile is a localfs mirror profile `p`. */
    private fun withDefaultProfile(body: (cfg: Path, lockFile: Path, run: () -> Ran) -> Unit) {
        val cfg = TestScratch.directory("autostart-cli")
        try {
            val root = Files.createDirectories(cfg.resolve("local")).toString().replace('\\', '/')
            val remote = Files.createDirectories(cfg.resolve("remote")).toString().replace('\\', '/')
            Files.writeString(
                cfg.resolve("config.toml"),
                "[general]\ndefault_profile = \"p\"\n\n[providers.p]\ntype = \"localfs\"\nmode = \"mirror\"\nsync_root = \"$root\"\nroot_path = \"$remote\"\n",
            )
            val lockFile = Files.createDirectories(cfg.resolve("p")).resolve(".lock")
            body(cfg, lockFile) {
                // A subprocess, as in MountVerbModeRefusalTest: a lock failure ends in System.exit.
                val process =
                    ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-Duser.home=${Files.createDirectories(cfg.resolve("home"))}",
                        "-jar", System.getProperty("unidrive.runtime.test.jar"),
                        "-c", cfg.toString(), "autostart",
                    ).redirectErrorStream(true).start()
                assertTrue(process.waitFor(60, TimeUnit.SECONDS), "`unidrive autostart` must terminate")
                val text = process.inputStream.bufferedReader().readText()
                Ran(process.exitValue(), text, text)
            }
        } finally {
            cfg.toFile().deleteRecursively()
        }
    }

    /** A subprocess holding [lockFile] as SYNC whose command line ends in `-jar <jar> <cli>`, as the launcher's does. */
    private fun <T> withHolderProcess(lockFile: Path, vararg cli: String, body: (Process) -> T): T {
        val process =
            ProcessBuilder(
                listOf(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), FakeLockHolder::class.java.name,
                    lockFile.toString(), "-jar", System.getProperty("unidrive.runtime.test.jar"),
                ) + cli,
            ).start()
        try {
            assertEquals("held", process.inputStream.bufferedReader().readLine(), "the holder took the lock")
            return body(process)
        } finally {
            process.outputStream.close() // the holder unlocks and exits at the end of its stdin
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the holder must exit")
        }
    }

    @Test
    fun `autostart with a live sync --watch holder exits 0 with one line and starts nothing`() = withDefaultProfile { cfg, lockFile, run ->
        // The holder's command line must be readable (Linux /proc; elsewhere the JDK may withhold it, and autostart then exits 1).
        org.junit.Assume.assumeTrue(Files.isReadable(Path.of("/proc/self/cmdline")))
        withHolderProcess(lockFile, "-c", cfg.toString(), "-p", "p", "sync", "--watch") { holder ->
            val r = run()
            assertEquals(0, r.exit, "a served profile is a clean exit; stderr: ${r.err}")
            assertTrue(r.out.contains("already served by `unidrive sync --watch`") && r.out.contains("PID ${holder.pid()}"), r.out)
            assertEquals(1, r.out.lines().count { it.contains("already served") }, "a single line: ${r.out}")
            assertTrue(!r.err.contains("Another `unidrive sync`"), "the lock-failure path was not reached: ${r.err}")
            assertTrue(!Files.exists(cfg.resolve("p").resolve("state.db")), "no sync was started: it would have created the state database")
        }
    }

    @Test
    fun `autostart with a live one-shot sync holder exits 1 so the unit retries`() = withDefaultProfile { cfg, lockFile, run ->
        withHolderProcess(lockFile, "-c", cfg.toString(), "-p", "p", "sync") {
            val r = run()
            assertEquals(1, r.exit, "a one-shot ends soon and serves nothing: Restart=on-failure must retry; out: ${r.out}")
            assertTrue(!r.out.contains("already served"), r.out)
        }
    }

    @Test
    fun `autostart with a held lock of unreadable identity still exits 1`() = withDefaultProfile { _, lockFile, run ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            Files.deleteIfExists(lockFile.resolveSibling(".lock.pid"))
            val r = run()
            assertEquals(1, r.exit, "a lock failure stays a failure; out: ${r.out}")
            assertTrue(!r.out.contains("already served"), r.out)
        } finally {
            held.unlock()
        }
    }
}

/** The command line of a launcher-started CLI: `java ... -jar <jar> [cli]`. */
private fun cli(vararg args: String): List<String> = listOf("-Xmx2g", "-jar", "unidrive.jar") + args

/** Holds the lock at `args[0]` as SYNC, says `held`, and lets go when its stdin ends. The rest of its arguments are its disguise. */
object FakeLockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val lock = ProcessLock(Path.of(args[0]))
        println(if (lock.tryLock(ProcessLock.Mode.SYNC)) "held" else "busy")
        System.out.flush()
        readlnOrNull()
        lock.unlock()
    }
}
