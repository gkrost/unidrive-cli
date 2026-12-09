package org.krost.unidrive.sync

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.io.LogPath
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `engine-core` group): the three refusal lines [StateDatabase] logs through the helpers of
 * `PendingUploadMigration.kt` build their text by string interpolation, so the guard's argument rule cannot see
 * them; each named the row's path in clear. The path now goes out as its `LogPath` hash, and the helpers log the
 * clear path on a DEBUG line beside the WARN or ERROR. The tests run on whatever key the process holds, which is
 * enough to prove the hash within one process.
 */
class PendingUploadMigrationLogPathTest {
    private val logger = LoggerFactory.getLogger(StateDatabase::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun setUp() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
    }

    private fun first(level: Level): String = appender.list.first { it.level == level }.formattedMessage

    @Test
    fun `a re-keyed row warns with its path hashed`() {
        logger.warnRekeyed("/kept.txt", null, mapOf("cloud-1" to false))

        val warn = first(Level.WARN)
        assertTrue(warn.contains(LogPath.of("/kept.txt")), warn)
        assertFalse(warn.contains("/kept.txt"), warn)
        assertTrue(warn.contains("cloud-1"), warn)
    }

    @Test
    fun `a re-keyed row logs its clear path at debug`() {
        logger.warnRekeyed("/kept.txt", null, mapOf("cloud-1" to false))

        assertTrue(first(Level.DEBUG).contains("/kept.txt"))
    }

    @Test
    fun `a stale pending copy is refused with its path hashed`() {
        logger.warnStalePendingCopy("/done.txt")

        val warn = first(Level.WARN)
        assertTrue(warn.contains(LogPath.of("/done.txt")), warn)
        assertFalse(warn.contains("/done.txt"), warn)
    }

    @Test
    fun `a stale pending copy logs its clear path at debug`() {
        logger.warnStalePendingCopy("/done.txt")

        assertTrue(first(Level.DEBUG).contains("/done.txt"))
    }

    @Test
    fun `a key collision is refused with its path hashed`() {
        logger.errorKeyCollision("/mine.txt", "local:6f1c0d1e-0000-4000-8000-000000000001")

        val error = first(Level.ERROR)
        assertTrue(error.contains(LogPath.of("/mine.txt")), error)
        assertFalse(error.contains("/mine.txt"), error)
    }

    @Test
    fun `a key collision logs its clear path at debug`() {
        logger.errorKeyCollision("/mine.txt", "local:6f1c0d1e-0000-4000-8000-000000000001")

        assertTrue(first(Level.DEBUG).contains("/mine.txt"))
    }
}
