package org.krost.unidrive.cli

import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.ProfileMode
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #1455 item 2: the daemon's own cleanup emits its phase lines in order (no daemon is started). */
class DaemonShutdownPhaseOrderTest {
    @Test
    fun `cleanup emits the shutdown phase names in order, each as done on an idle runtime`() {
        val dir = TestScratch.directory("daemon-phase-order")
        val runtime =
            DaemonRuntime(
                profileMode = ProfileMode.MOUNT,
                profileName = "p",
                lockFile = dir.resolve(".lock.pid"),
                dbPath = dir.resolve("state.db"),
                syncRoot = dir,
                socketPath = dir.resolve("s.sock"),
                providerFactory = { error("no provider is built") },
            )
        val lines = mutableListOf<String>()
        runtime.phases = ShutdownPhases({ lines += it })
        runtime.cleanup()
        val names = lines.map { Regex("phase '([^']+)' (done|failed)").find(it)!!.groupValues[1] }
        assertEquals(listOf("ipc-close", "provider-close", "quota-persist", "database-close", "lock-release"), names)
        assertEquals(true, lines.all { " done in " in it }, lines.toString())
    }

    @Test
    fun `cleanup names a database that fails to close as failed and still releases the lock`() {
        val dir = TestScratch.directory("daemon-phase-db-fails")
        val lockFile = dir.resolve(".lock.pid")
        val runtime =
            DaemonRuntime(
                profileMode = ProfileMode.MOUNT,
                profileName = "p",
                lockFile = lockFile,
                dbPath = dir.resolve("state.db"),
                syncRoot = dir,
                socketPath = dir.resolve("s.sock"),
                providerFactory = { error("no provider is built") },
            )
        val database = StateDatabase(dir.resolve("state.db")).also { it.initialize() }
        val held = ProcessLock(lockFile)
        assertTrue(held.tryLock(ProcessLock.Mode.DAEMON))
        runtime.db = database
        runtime.lock = held
        runtime.closeDatabase = { throw java.io.IOException("disk busy") }
        val lines = mutableListOf<String>()
        runtime.phases = ShutdownPhases({ lines += it })
        try {
            runtime.cleanup()
            assertTrue(lines.any { "'database-close' failed: IOException" in it }, lines.toString())
            assertTrue(lines.any { "'lock-release' done" in it }, lines.toString())
            val next = ProcessLock(lockFile)
            assertTrue(next.tryLock(ProcessLock.Mode.DAEMON), "the lock is free after the cleanup")
            next.unlock()
        } finally {
            database.close()
        }
    }
}
