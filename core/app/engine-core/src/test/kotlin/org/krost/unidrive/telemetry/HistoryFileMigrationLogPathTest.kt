package org.krost.unidrive.telemetry

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `engine-core` group, review F2): the failed-rename WARN of [HistoryFileMigration] carries the
 * exception's simple name only — NIO move exceptions carry the file's path as their message, which is the profile
 * folder's telemetry database named in clear. The clear message stays on the DEBUG line beside the WARN; the two
 * file names in the template are fixed constants, the same for every install.
 */
class HistoryFileMigrationLogPathTest {
    private lateinit var dir: Path
    private val logger = LoggerFactory.getLogger(HistoryFileMigration::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-history-migration-logpath")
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

    private fun warn(): String = appender.list.first { it.level == Level.WARN }.formattedMessage

    private fun debug(): String = appender.list.first { it.level == Level.DEBUG }.formattedMessage

    @Test
    fun `a failed rename warns with the kind of the failure and no file path`() {
        // The old database is there, the move seam fails with an NIO exception whose message is the sidecar's path.
        Files.writeString(dir.resolve(HistoryFileMigration.LEGACY_NAME), "x")
        val sidecar = dir.resolve(HistoryFileMigration.LEGACY_NAME + "-wal")

        val resolved = HistoryFileMigration.resolve(dir) { _, _ -> throw NoSuchFileException(sidecar.toString()) }

        assertEquals(dir.resolve(HistoryFileMigration.LEGACY_NAME), resolved, "the old file stays where it is")
        val warn = warn()
        assertTrue(warn.contains(HistoryFileMigration.LEGACY_NAME), warn)
        assertTrue(warn.contains("NoSuchFileException"), warn)
        assertFalse(warn.contains(sidecar.toString()), warn)
        assertFalse(warn.contains(dir.toString()), warn)
    }

    @Test
    fun `a failed rename logs the clear message at debug`() {
        Files.writeString(dir.resolve(HistoryFileMigration.LEGACY_NAME), "x")
        val sidecar = dir.resolve(HistoryFileMigration.LEGACY_NAME + "-wal")

        HistoryFileMigration.resolve(dir) { _, _ -> throw NoSuchFileException(sidecar.toString()) }

        val debug = debug()
        assertTrue(debug.contains(sidecar.toString()), debug)
    }
}
