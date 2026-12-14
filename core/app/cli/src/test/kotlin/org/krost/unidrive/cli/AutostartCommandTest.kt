package org.krost.unidrive.cli

import org.krost.unidrive.sync.ProfileMode
import kotlin.test.Test
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.testing.TestScratch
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
}
