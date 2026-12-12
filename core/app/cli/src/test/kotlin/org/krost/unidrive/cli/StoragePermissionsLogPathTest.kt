package org.krost.unidrive.cli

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
 * #1161 (S7, `cli` group): the restriction WARN of [StoragePermissions] names the path only as its `LogPath`
 * hash, and the outcome only by its kind — its `reason` wraps an arbitrary exception message and can carry the
 * path itself (for instance "Refusing to restrict a link or junction: …"). The clear path and the full outcome
 * stay on the DEBUG line beside it. The tests run on whatever key the process holds, which is enough to prove
 * the hash within one process.
 */
class StoragePermissionsLogPathTest {
    private lateinit var scratch: Path
    private lateinit var blocked: Path
    private lateinit var appender: ListAppender<ILoggingEvent>

    @BeforeTest
    fun setUp() {
        scratch = TestScratch.directory("storage-permissions-logpath-test")
        // A cache root under a regular file: Files.createDirectories throws, restrictCacheAndLogs answers
        // OwnerOnly.Outcome.Failed, whose reason carries the clear path — the WARN must carry neither.
        blocked = Files.writeString(scratch.resolve("regular-file"), "x").resolve("cache-root")
        val logger = LoggerFactory.getLogger(StoragePermissions::class.java) as Logger
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        (LoggerFactory.getLogger(StoragePermissions::class.java) as Logger).detachAppender(appender)
        appender.stop()
    }

    private fun warnEvent(): ILoggingEvent = appender.list.first { it.level == Level.WARN }

    @Test
    fun `a_failed_restriction_warns_with_the_path_hash_and_no_clear_path`() {
        StoragePermissions.restrictCacheAndLogs(blocked, null)

        val warn = warnEvent().formattedMessage
        assertTrue(warn.contains(LogPath.of(blocked)), warn)
        assertFalse(warn.contains(blocked.toString()), warn)
        assertFalse(warn.contains("Not a directory"), warn)
    }

    @Test
    fun `a_failed_restriction_warn_names_the_outcome_kind_and_not_its_reason`() {
        StoragePermissions.restrictCacheAndLogs(blocked, null)

        val warn = warnEvent().formattedMessage
        assertTrue(warn.contains("Failed"), warn)
        assertFalse(warn.contains("reason="), warn)
    }

    @Test
    fun `a_failed_restriction_logs_the_clear_path_and_the_full_outcome_at_debug`() {
        StoragePermissions.restrictCacheAndLogs(blocked, null)

        val debug = appender.list.first { it.level == Level.DEBUG }.formattedMessage
        assertTrue(debug.contains(blocked.toString()), debug)
        // The full outcome, not its kind alone: the wording of its reason is the platform's ("Not a directory" on
        // Linux, only the path on Windows), so the test asserts the outcome's shape, not the platform's text.
        assertTrue(debug.contains("Failed(reason="), debug)
    }
}
