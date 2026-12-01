package org.krost.unidrive.cli

import org.krost.unidrive.io.OwnerOnly
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#37: the stop reason at INFO and the run record. One test per invariant. */
class DaemonRunRecordTest {
    private val infos = mutableListOf<String>()
    private val warns = mutableListOf<String>()

    private fun record(
        file: Path,
        pid: Long = 4242,
        beforeCommit: (Path) -> Unit = {},
    ) = DaemonRunRecord(file, pid, { Instant.parse("2026-12-01T10:00:00Z") }, { infos += it }, { warns += it }, beforeCommit)

    private fun dir(): Path = Files.createTempDirectory("daemon-run-record")

    private fun stopLines() = infos.filter { it.startsWith("daemon: stopping, reason:") }

    @Test
    fun `a stop seen by the shutdown hook logs its reason exactly once`() {
        val r = record(dir().resolve("daemon.run")).also { it.begin() }
        r.signalled()
        r.requested()
        r.fatal(IllegalStateException("x"))
        assertEquals(1, stopLines().size)
        assertTrue(stopLines().single().contains("shutdown hook"))
    }

    @Test
    fun `a daemon_shutdown stop logs its reason exactly once even when the hook runs after it`() {
        val r = record(dir().resolve("daemon.run")).also { it.begin() }
        assertEquals(7, r.around { 7 })
        r.signalled()
        assertEquals(1, stopLines().size)
        assertTrue(stopLines().single().contains("daemon.shutdown"))
    }

    @Test
    fun `a fatal error logs its reason once with its type and leaves the record unmarked`() {
        val file = dir().resolve("daemon.run")
        val r = record(file).also { it.begin() }
        assertFailsWith<IllegalStateException> { r.around { throw IllegalStateException("boom") } }
        r.signalled() // the exit that follows runs the hook
        assertEquals(1, stopLines().size)
        assertTrue(stopLines().single().contains("java.lang.IllegalStateException"))
        assertTrue(Files.readAllLines(file).contains("clean=false"))
    }

    @Test
    fun `an orderly stop marks the record clean and the next start says nothing`() {
        val file = dir().resolve("daemon.run")
        record(file).also { it.begin() }.requested()
        assertTrue(Files.readAllLines(file).contains("clean=true"))
        record(file).begin()
        assertTrue(warns.isEmpty(), warns.toString())
    }

    @Test
    fun `a killed run leaves the record unmarked and the next start reports it in one line`() {
        val file = dir().resolve("daemon.run")
        record(file, pid = 31337).begin() // no stop: killed
        record(file, pid = 1).begin()
        assertEquals(1, warns.size)
        assertTrue(warns.single().startsWith("the previous daemon did not stop in order"))
        assertTrue(warns.single().contains("pid 31337") && warns.single().contains("2026-12-01T10:00:00Z"))
    }

    @Test
    fun `a missing record does not stop the daemon from starting and says nothing`() {
        val file = dir().resolve("daemon.run")
        record(file).begin()
        assertTrue(warns.isEmpty())
        assertTrue(Files.isRegularFile(file))
    }

    @Test
    fun `a corrupt record does not stop the daemon from starting and is replaced`() {
        val file = dir().resolve("daemon.run")
        Files.write(file, byteArrayOf(0, -1, -2, 0x3d, 10))
        record(file).begin()
        assertEquals(1, warns.size)
        assertTrue(warns.single().contains("unreadable"))
        assertTrue(Files.readAllLines(file).contains("clean=false"))
    }

    @Test
    fun `a record that cannot be written does not stop the daemon from starting`() {
        val file = dir().resolve("missing-folder").resolve("daemon.run")
        val r = record(file)
        r.begin()
        r.requested()
        assertFalse(Files.exists(file))
        assertTrue(warns.any { it.contains("could not be written") })
        assertEquals(1, stopLines().size)
    }

    @Test
    fun `a daemon that never began leaves the record and the log alone`() {
        val file = dir().resolve("daemon.run")
        Files.write(file, listOf("pid=1", "started=x", "clean=false"))
        val r = record(file) // refused by the profile lock: begin never ran
        r.signalled()
        assertTrue(stopLines().isEmpty())
        assertTrue(Files.readAllLines(file).contains("clean=false"))
        assertTrue(Files.readAllLines(file).contains("pid=1"))
    }

    @Test
    fun `the run record is owner-only like the other files in the profile folder`() {
        val d = dir()
        val file = d.resolve("daemon.run")
        OwnerOnly.requireDirectory(d)
        record(file).also { it.begin() }.requested()
        assertNull(OwnerOnly.ownerProblem(file))
        assertEquals(OwnerOnly.Outcome.Unchanged, OwnerOnly.restrictFile(file)) // the mode, not only the owner
    }

    @Test
    fun `a shutdown whose cleanup did not finish in time is recorded as unclean`() {
        val file = dir().resolve("daemon.run")
        val r = record(file).also { it.begin() }
        var seenWhileWaiting: List<String> = emptyList()
        r.onShutdownSignal {
            seenWhileWaiting = Files.readAllLines(file) // the cleanup is still running: nothing marked yet
            false
        }
        assertTrue(seenWhileWaiting.contains("clean=false"))
        assertEquals(1, stopLines().size)
        val lines = Files.readAllLines(file)
        assertTrue(lines.contains("clean=false") && lines.contains("fatal=shutdown timed out"), lines.toString())
        record(file, pid = 1).begin()
        assertEquals(1, warns.size)
        assertTrue(warns.single().contains("ended with shutdown timed out"), warns.toString())
    }

    @Test
    fun `a shutdown whose cleanup finished is recorded as clean only after the wait`() {
        val file = dir().resolve("daemon.run")
        val r = record(file).also { it.begin() }
        var seenWhileWaiting: List<String> = emptyList()
        r.onShutdownSignal {
            seenWhileWaiting = Files.readAllLines(file)
            true
        }
        assertTrue(seenWhileWaiting.contains("clean=false"), seenWhileWaiting.toString())
        assertTrue(Files.readAllLines(file).contains("clean=true"))
        record(file, pid = 1).begin()
        assertTrue(warns.isEmpty(), warns.toString())
    }

    @Test
    fun `a fatal stop is not overwritten as clean by the hook that follows`() {
        val file = dir().resolve("daemon.run")
        val r = record(file).also { it.begin() }
        assertFailsWith<IllegalStateException> { r.around { throw IllegalStateException("boom") } }
        r.onShutdownSignal { true }
        assertTrue(Files.readAllLines(file).contains("clean=false"))
    }

    @Test
    fun `concurrent writes from the serve thread and the hook leave a parseable record`() {
        val file = dir().resolve("daemon.run")
        val r = record(file).also { it.begin() }
        r.signalled()
        val start = java.util.concurrent.CountDownLatch(1)
        val threads =
            (0 until 8).map { i ->
                Thread {
                    start.await()
                    repeat(25) { r.settled(clean = i % 2 == 0) }
                }.also { it.start() }
            }
        start.countDown()
        threads.forEach { it.join() }
        val lines = Files.readAllLines(file)
        assertEquals(listOf("pid", "started", "clean"), lines.map { it.substringBefore('=') }, lines.toString())
        assertTrue(lines.last() == "clean=true" || lines.last() == "clean=false")
        assertTrue(warns.isEmpty(), warns.toString())
    }

    @Test
    fun `a failed write leaves the previous record intact`() {
        val file = dir().resolve("daemon.run")
        var fail = false
        val r = record(file, beforeCommit = { if (fail) throw java.io.IOException("disk full") }).also { it.begin() }
        val before = Files.readAllBytes(file)
        fail = true
        r.requested()
        assertTrue(before.contentEquals(Files.readAllBytes(file)))
        assertTrue(warns.any { it.contains("could not be written") })
        assertEquals(1, Files.list(file.parent).use { it.count() }) // no temp file left behind
    }
}
