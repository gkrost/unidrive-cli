package org.krost.unidrive.sync

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.io.OwnerOnly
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
 * #1161 (S7, `engine-core` group): the two WARN lines of [SqliteConnections] name the database file only as its
 * `LogPath` hash. The journal-mode WARN keeps the mode's token but not the busy message it can wrap, and the
 * restriction WARN keeps the outcome's kind, not its reason (which wraps exception text). The clear file, the full
 * mode and the full outcome stay on the DEBUG lines beside them. The tests run on whatever key the process holds,
 * which is enough to prove the hash within one process.
 */
class SqliteConnectionsLogPathTest {
    private lateinit var dir: Path
    private val logger = LoggerFactory.getLogger(SqliteConnections::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-sqlite-logpath")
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
    fun `a file that keeps its journal mode warns with the file hashed and no busy message`() {
        val file = dir.resolve("stuck.db")
        SqliteConnections.open(WalSwitchRefusingConnector(busy = true), file, SqliteConnections.Settings(wal = true), logger).use { it.close() }

        val warn = warn()
        assertTrue(warn.contains(LogPath.of(file)), warn)
        assertFalse(warn.contains(file.toString()), warn)
        assertFalse(warn.contains("SQLITE_BUSY"), warn)
        assertTrue(warn.contains("unchanged"), warn)
    }

    @Test
    fun `a file that keeps its journal mode logs the clear file and the busy message at debug`() {
        val file = dir.resolve("stuck.db")

        SqliteConnections.open(WalSwitchRefusingConnector(busy = true), file, SqliteConnections.Settings(wal = true), logger).use { it.close() }

        val debug = debug()
        assertTrue(debug.contains(file.toString()), debug)
        assertTrue(debug.contains("SQLITE_BUSY"), debug)
    }

    @Test
    fun `a refused restriction warns with the file hashed and the outcome only by kind`() {
        val db = dir.resolve("f.db")
        Files.createFile(db)
        val connector =
            object : StateDatabaseConnector by JdbcStateDatabaseConnector {
                override fun restrictToOwner(file: Path): OwnerOnly.Outcome = OwnerOnly.Outcome.Failed("cannot restrict $file: not supported here")
            }

        SqliteConnections.restrictSidecars(connector, db, includeMainFile = true, log = logger)

        val warn = warn()
        assertTrue(warn.contains(LogPath.of(db)), warn)
        assertFalse(warn.contains(db.toString()), warn)
        assertFalse(warn.contains("cannot restrict"), warn)
        assertTrue(warn.contains("Failed"), warn)
    }

    @Test
    fun `a refused restriction logs the clear file and the full outcome at debug`() {
        val db = dir.resolve("f.db")
        Files.createFile(db)
        val reason = "cannot restrict: not supported here"
        val connector =
            object : StateDatabaseConnector by JdbcStateDatabaseConnector {
                override fun restrictToOwner(file: Path): OwnerOnly.Outcome = OwnerOnly.Outcome.Failed(reason)
            }

        SqliteConnections.restrictSidecars(connector, db, includeMainFile = true, log = logger)

        val debug = debug()
        assertTrue(debug.contains(db.toString()), debug)
        assertTrue(debug.contains(reason), debug)
    }
}
