package org.krost.unidrive.hydration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `hydration` group): the client-set-time WARN names the cloud path only as its `LogPath` hash, and the
 * failure only by its kind — the filesystem exception's message is the cache copy's clear local path (D2). The clear
 * cloud path and the full message stay on the DEBUG line beside it.
 */
class ClientSetTimeLogPathTest {
    private lateinit var scratch: Path
    private lateinit var cachePath: Path
    private lateinit var appender: ListAppender<ILoggingEvent>
    private val logger = LoggerFactory.getLogger("test.client-set-time-logpath") as Logger
    private val path = "/docs/report.txt"

    @BeforeTest
    fun setUp() {
        scratch = TestScratch.directory("client-set-time-logpath-test")
        // A cache copy that does not exist: setLastModifiedTime answers NoSuchFileException, whose message is the path.
        cachePath = scratch.resolve("no-such-folder").resolve("report.txt")
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
    }

    private fun line(level: Level): String = appender.list.first { it.level == level }.formattedMessage

    @Test
    fun `a_failed_client_set_time_warns_with_the_path_hash_and_no_clear_path`() {
        carryClientSetTime(path, cachePath, mtimeMillis = 1_700_000_000_000L, logger)

        val warn = line(Level.WARN)
        assertTrue(warn.contains(LogPath.of(path)), warn)
        assertTrue(warn.contains("NoSuchFileException"), warn)
        assertFalse(warn.contains(path), warn)
        assertFalse(warn.contains(cachePath.toString()), warn)
    }

    @Test
    fun `a_failed_client_set_time_logs_the_clear_path_and_the_message_at_debug`() {
        carryClientSetTime(path, cachePath, mtimeMillis = 1_700_000_000_000L, logger)

        val debug = line(Level.DEBUG)
        assertTrue(debug.contains(path), debug)
        assertTrue(debug.contains(cachePath.toString()), debug)
    }
}
