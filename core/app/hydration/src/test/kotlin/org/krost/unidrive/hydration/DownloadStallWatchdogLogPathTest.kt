package org.krost.unidrive.hydration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.io.LogPath
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `hydration` group): the stall WARN names the download's cloud path only as its `LogPath` hash; the clear
 * path stays on the DEBUG line beside it. Virtual time only, like [DownloadStallWatchdogTest].
 */
class DownloadStallWatchdogLogPathTest {
    private lateinit var appender: ListAppender<ILoggingEvent>
    private val logger = LoggerFactory.getLogger(DownloadStallWatchdog::class.java) as Logger
    private val path = "/docs/big.bin"

    @BeforeTest
    fun setUp() {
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
    fun `a_stalled_download_warns_with_the_path_hash_and_no_clear_path`() =
        runTest {
            val watchdog = DownloadStallWatchdog(timeoutMs = 60_000L, attempts = 2)
            var attempts = 0

            watchdog.run(path, bytesStaged = { 0L }) {
                attempts++
                if (attempts == 1) awaitCancellation()
                "done"
            }

            assertEquals(2, attempts)
            val warn = line(Level.WARN)
            assertTrue(warn.contains(LogPath.of(path)), warn)
            assertFalse(warn.contains(path), warn)
        }

    @Test
    fun `a_stalled_download_logs_the_clear_path_at_debug`() =
        runTest {
            val watchdog = DownloadStallWatchdog(timeoutMs = 60_000L, attempts = 2)
            var attempts = 0

            watchdog.run(path, bytesStaged = { 0L }) {
                attempts++
                if (attempts == 1) awaitCancellation()
                "done"
            }

            assertEquals(2, attempts)
            assertTrue(line(Level.DEBUG).contains(path))
        }
}
