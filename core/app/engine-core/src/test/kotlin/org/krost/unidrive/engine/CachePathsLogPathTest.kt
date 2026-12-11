package org.krost.unidrive.engine

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `engine-core` group): the once-per-row WARN of [CachePaths] names the row's path only as its `LogPath`
 * hash; the clear path stays on the DEBUG line beside it. The tests run on whatever key the process holds, which is
 * enough to prove the hash within one process.
 */
class CachePathsLogPathTest {
    private lateinit var dir: Path
    private val logger = LoggerFactory.getLogger("cache-paths-logpath-test") as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-cache-paths-logpath")
        Files.createDirectories(dir)
        appender.start()
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `a row whose path does not resolve inside the cache warns with the path hashed`() {
        val path = "/../escape-${System.nanoTime()}.txt"

        val resolved = CachePaths.forRow(path, logger) { CachePaths.resolveInside(dir, it) }

        assertEquals(null, resolved)
        val warn = appender.list.first { it.level == Level.WARN }.formattedMessage
        assertTrue(warn.contains(LogPath.of(path)), warn)
        assertFalse(warn.contains(path), warn)
    }

    @Test
    fun `a row whose path does not resolve inside the cache logs the clear path at debug`() {
        val path = "/../escape-${System.nanoTime()}.txt"

        CachePaths.forRow(path, logger) { throw InvalidPathException(it, "not a name here") }

        val debug = appender.list.first { it.level == Level.DEBUG }.formattedMessage
        assertTrue(debug.contains(path), debug)
    }
}
