package org.krost.unidrive.hydration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `hydration` group): the placement-telemetry WARN names the path only as its `LogPath` hash, and the
 * database failure only by its kind — its `toString` would carry the failure's text (D2). The clear path and the
 * full failure stay on the DEBUG line beside it. The write is made to fail by closing the database first.
 */
class HydrationStatsLogPathTest {
    private lateinit var dir: Path
    private lateinit var db: StateDatabase
    private lateinit var scope: CoroutineScope
    private lateinit var appender: ListAppender<ILoggingEvent>
    private val logger = LoggerFactory.getLogger("org.krost.unidrive.hydration.HydrationStats") as Logger
    private val path = "/docs/report.txt"

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("hydration-stats-logpath-test")
        db = StateDatabase(dir.resolve("state.db")).also { it.initialize() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        logger.detachAppender(appender)
        appender.stop()
        runCatching { db.close() }
    }

    private fun line(level: Level): String = appender.list.first { it.level == level }.formattedMessage

    @Test
    fun `a_failed_placement_warns_with_the_path_hash_and_neither_the_clear_path_nor_the_failure_text`() {
        db.close()

        HydrationStats(db, scope, flushIntervalMs = 0).placement(path, "download")

        val warn = line(Level.WARN)
        assertTrue(warn.contains(LogPath.of(path)), warn)
        assertFalse(warn.contains(path), warn)
        assertFalse(warn.contains("database connection closed"), warn)
    }

    @Test
    fun `a_failed_placement_logs_the_clear_path_and_the_failure_at_debug`() {
        db.close()

        HydrationStats(db, scope, flushIntervalMs = 0).placement(path, "download")

        val debug = line(Level.DEBUG)
        assertTrue(debug.contains(path), debug)
        assertTrue(debug.contains("Exception"), debug)
    }
}
