package org.krost.unidrive.cli

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.io.OwnerOnly
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `cli` group, review of #1420): the backup WARN of `sync`/`refresh --reset` names the copy's path
 * only as its `LogPath` hash — the `OwnerOnly.Outcome` it logs wraps an exception message that can carry the
 * path again (OwnerOnly refuses links by name), so at WARN only the outcome's kind stands (D2); the clear path
 * and the full outcome stay on the DEBUG line beside it.
 *
 * A failed restriction is unreachable end-to-end on a POSIX sandbox (the backup owns the copy it restricts), so
 * the tests inject the outcome through [StateReset.restrictFile] — the seam mirrors `OwnerOnlyAtomicWrite`'s
 * `restrict` step — with the message shape OwnerOnly really produces for a link refusal.
 */
class StateResetLogPathTest {
    private lateinit var dir: Path
    private lateinit var dbPath: Path
    private lateinit var db: StateDatabase
    private lateinit var appender: ListAppender<ILoggingEvent>

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("state-reset-logpath-test")
        dbPath = dir.resolve("state.db")
        db = StateDatabase(dbPath).also { it.initialize() }
        val logger = LoggerFactory.getLogger(StateReset::class.java) as Logger
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        StateReset.restrictFile = OwnerOnly::restrictFile
        (LoggerFactory.getLogger(StateReset::class.java) as Logger).detachAppender(appender)
        appender.stop()
        runCatching { db.close() }
    }

    private fun backupOfFailingCopy(): Path {
        StateReset.restrictFile = { OwnerOnly.Outcome.Failed("Refusing to restrict a link or junction: $it") }
        val target = checkNotNull(StateReset.backup(dbPath, Instant.parse("2026-12-09T10:15:00Z")))
        return target
    }

    private fun warnLine(): String =
        appender.list.first { it.level == ch.qos.logback.classic.Level.WARN }.formattedMessage

    private fun debugLine(): String =
        appender.list.first { it.level == ch.qos.logback.classic.Level.DEBUG }.formattedMessage

    @Test
    fun `a_failed_backup_restriction_warns_with_the_path_hash_and_no_clear_path`() {
        val target = backupOfFailingCopy()

        val warn = warnLine()
        assertTrue(warn.contains(LogPath.of(target)), warn)
        assertTrue(warn.contains("Failed"), warn)
        assertFalse(warn.contains(target.toString()), warn)
        assertFalse(warn.contains("Refusing to restrict"), warn)
        assertFalse(warn.contains("reason="), warn)
    }

    @Test
    fun `a_failed_backup_restriction_logs_the_clear_path_and_the_full_outcome_at_debug`() {
        val target = backupOfFailingCopy()

        val debug = debugLine()
        assertTrue(debug.contains(target.toString()), debug)
        assertTrue(debug.contains("Refusing to restrict a link or junction"), debug)
    }
}
