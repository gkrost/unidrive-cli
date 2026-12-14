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
    fun `autostart sees a live sync holder of the profile and names it`() = withScratchLock { lockFile ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            val holder = assertNotNull(liveProfileHolder(lockFile))
            assertEquals(ProcessLock.Mode.SYNC, holder.mode)
            val line = alreadyServedLine("p", holder)
            assertTrue(line.contains("'p'") && line.contains("`unidrive sync`") && line.contains("PID ${holder.pid}"), line)
            assertTrue(!line.contains("\n"), "a single line")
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

    @Test
    fun `autostart with a live sync holder exits 0 with one line and starts nothing`() = withDefaultProfile { cfg, lockFile, run ->
        val held = ProcessLock(lockFile)
        try {
            assertTrue(held.tryLock(ProcessLock.Mode.SYNC))
            val r = run()
            assertEquals(0, r.exit, "a served profile is a clean exit; stderr: ${r.err}")
            assertTrue(r.out.contains("already served by `unidrive sync`") && r.out.contains("PID ${ProcessHandle.current().pid()}"), r.out)
            assertEquals(1, r.out.lines().count { it.contains("already served") }, "a single line: ${r.out}")
            assertTrue(!r.err.contains("Another `unidrive sync`"), "the lock-failure path was not reached: ${r.err}")
            assertTrue(!Files.exists(cfg.resolve("p").resolve("state.db")), "no sync was started: it would have created the state database")
            assertEquals(ProcessHandle.current().pid(), held.readHolderInfo()?.pid, "the holder is still the test")
        } finally {
            held.unlock()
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
