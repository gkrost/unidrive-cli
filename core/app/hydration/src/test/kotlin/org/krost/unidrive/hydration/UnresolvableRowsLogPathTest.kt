package org.krost.unidrive.hydration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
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
 * #1161 (S7, `hydration` group): the `#40` unresolvable-row WARN names the path only as its `LogPath` hash. The
 * `reason` stays at WARN: it is a fixed token or the name-free sentence "nothing is at its path in the cloud"
 * ([AtPath.Unusable]'s KDoc: the reason names no file). The clear path stays on the DEBUG line beside it.
 */
class UnresolvableRowsLogPathTest {
    private lateinit var dir: Path
    private lateinit var db: StateDatabase
    private lateinit var appender: ListAppender<ILoggingEvent>
    private val logger = LoggerFactory.getLogger("test.unresolvable-rows-logpath") as Logger
    private val path = "/docs/report.txt"

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unresolvable-rows-logpath-test")
        db = StateDatabase(dir.resolve("state.db"), inMemory = true).also { it.initialize() }
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
        runCatching { db.close() }
    }

    private fun line(level: Level): String = appender.list.first { it.level == level }.formattedMessage

    @Test
    fun `an_unresolvable_row_warns_with_the_path_hash_and_no_clear_path`() {
        db.unresolvedRow(path, "stale-id", IllegalStateException("gone by id"), UnresolvableRowException.FOLDER, logger)

        val warn = line(Level.WARN)
        assertTrue(warn.contains(LogPath.of(path)), warn)
        assertFalse(warn.contains(path), warn)
    }

    @Test
    fun `an_unresolvable_row_logs_the_clear_path_at_debug`() {
        db.unresolvedRow(path, "stale-id", IllegalStateException("gone by id"), null, logger)

        val debug = line(Level.DEBUG)
        assertTrue(debug.contains(path), debug)
        assertTrue(debug.contains("nothing is at its path in the cloud"), debug)
    }
}
