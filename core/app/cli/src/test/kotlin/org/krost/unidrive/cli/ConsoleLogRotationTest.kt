package org.krost.unidrive.cli

import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #1455 item 3: the spawn log keeps N earlier generations, never more. */
class ConsoleLogRotationTest {
    private val dir = TestScratch.directory("console-log-rotation")
    private val log = dir.resolve("daemon-spawn.log")

    private fun start(content: String, keep: Int = CONSOLE_LOG_GENERATIONS) {
        preservePreviousConsoleLog(log, keep)
        Files.writeString(log, content)
    }

    private fun names(): Set<String> = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList().toSet() }

    @Test
    fun `rotation keeps the configured number of generations and never more`() {
        for (i in 1..6) start("run-$i")
        assertEquals(setOf("daemon-spawn.log", "daemon-spawn.log.previous", "daemon-spawn.log.previous.2"), names())
        assertEquals("run-6", Files.readString(log))
        assertEquals("run-5", Files.readString(dir.resolve("daemon-spawn.log.previous")))
        assertEquals("run-4", Files.readString(dir.resolve("daemon-spawn.log.previous.2")))
    }

    @Test
    fun `rotation with three generations keeps three`() {
        for (i in 1..8) start("run-$i", keep = 3)
        assertEquals(4, names().size)
        assertEquals("run-5", Files.readString(dir.resolve("daemon-spawn.log.previous.3")))
    }

    @Test
    fun `rotation with no log yet creates nothing`() {
        preservePreviousConsoleLog(log)
        assertTrue(names().isEmpty())
    }

    @Test
    fun `rotation survives a missing middle generation`() {
        start("run-1")
        start("run-2")
        start("run-3")
        Files.delete(dir.resolve("daemon-spawn.log.previous"))
        start("run-4")
        assertEquals("run-4", Files.readString(log))
        assertEquals("run-3", Files.readString(dir.resolve("daemon-spawn.log.previous")))
        assertEquals("run-1", Files.readString(dir.resolve("daemon-spawn.log.previous.2")))
    }

    @Test
    fun `rotation survives an old generation that cannot be replaced`() {
        start("run-1")
        // The oldest slot is a non-empty folder: moving onto it fails, which must not fail the start.
        val blocker = dir.resolve("daemon-spawn.log.previous.2")
        Files.createDirectory(blocker)
        Files.writeString(blocker.resolve("keep"), "x")
        start("run-2")
        start("run-3")
        assertEquals("run-3", Files.readString(log))
        assertTrue(Files.isDirectory(blocker), "the unreplaceable entry is left alone")
        assertFalse(names().any { it.endsWith(".3") })
    }

    @Test
    fun `rotation with a keep below one does nothing`() {
        Files.writeString(log, "run-1")
        preservePreviousConsoleLog(log, 0)
        assertEquals("run-1", Files.readString(log))
        assertEquals(setOf("daemon-spawn.log"), names())
    }

    @Test
    fun `a log that cannot be moved leaves every kept generation unchanged`() {
        for (i in 1..3) start("run-$i")
        // run-3 is the head, .previous = run-2, .previous.2 = run-1; the head cannot be renamed (held open on Windows).
        val refuseHead: (java.nio.file.Path, java.nio.file.Path) -> Unit = { from, to ->
            if (from == log) throw java.nio.file.FileSystemException(from.toString())
            Files.move(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        preservePreviousConsoleLog(log, CONSOLE_LOG_GENERATIONS, refuseHead)
        assertEquals("run-3", Files.readString(log))
        assertEquals("run-2", Files.readString(dir.resolve("daemon-spawn.log.previous")))
        assertEquals("run-1", Files.readString(dir.resolve("daemon-spawn.log.previous.2")))
        assertEquals(setOf("daemon-spawn.log", "daemon-spawn.log.previous", "daemon-spawn.log.previous.2"), names())
    }

    @Test
    fun `a head whose last move fails is put back under its own name`() {
        start("run-1")
        start("run-2")
        val previous = dir.resolve("daemon-spawn.log.previous")
        val refuseLast: (java.nio.file.Path, java.nio.file.Path) -> Unit = { from, to ->
            if (to == previous) throw java.nio.file.FileSystemException(to.toString())
            Files.move(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        preservePreviousConsoleLog(log, CONSOLE_LOG_GENERATIONS, refuseLast)
        assertEquals("run-2", Files.readString(log))
        assertFalse(names().any { it.endsWith(".rotating") }, "no .rotating file is left behind")
        assertEquals("run-1", Files.readString(dir.resolve("daemon-spawn.log.previous.2")))
    }
}
