package org.krost.unidrive.hydration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `hydration` group): the open_write refusal WARN names the cloud path and the cache path only as their
 * `LogPath` hashes; both clear paths (control characters sanitised, as the module prints them) stay on the DEBUG line
 * beside it. The cloud path is hashed by its cloud-relative spelling, the cache path by its absolute local spelling —
 * the two strings the line names today.
 */
class CacheFolderLogPathTest {
    private lateinit var scratch: Path
    private lateinit var cachePath: Path
    private lateinit var appender: ListAppender<ILoggingEvent>
    private val logger = LoggerFactory.getLogger("test.cache-folder-logpath") as Logger
    private val path = "/docs/report.txt"

    @BeforeTest
    fun setUp() {
        scratch = TestScratch.directory("cache-folder-logpath-test")
        cachePath = scratch.resolve("outside").resolve("report.txt")
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
    }

    private fun refuse() {
        refusedOutsideCache(path, cachePath, logger)
    }

    private fun line(level: Level): String = appender.list.first { it.level == level }.formattedMessage

    @Test
    fun `an open_write_refusal_warns_with_both_path_hashes_and_no_clear_path`() {
        refuse()

        val warn = line(Level.WARN)
        assertTrue(warn.contains(LogPath.of(path)), warn)
        assertTrue(warn.contains(LogPath.of(cachePath)), warn)
        assertFalse(warn.contains(path), warn)
        assertFalse(warn.contains(cachePath.toString()), warn)
    }

    @Test
    fun `an open_write_refusal_logs_both_clear_paths_at_debug`() {
        refuse()

        val debug = line(Level.DEBUG)
        assertTrue(debug.contains(path), debug)
        assertTrue(debug.contains(cachePath.toString()), debug)
        Files.exists(scratch)
    }
}
