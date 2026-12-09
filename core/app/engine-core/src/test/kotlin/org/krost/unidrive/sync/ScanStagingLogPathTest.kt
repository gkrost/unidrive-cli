package org.krost.unidrive.sync

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.CloudItem
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `engine-core` group): the two WARN lines of [ScanStaging] name the staging file only as its `LogPath`
 * hash — both carried `e.message`, which holds the file name again. The clear file and the message stay on the
 * DEBUG lines beside them. The tests run on whatever key the process holds, which is enough to prove the hash
 * within one process.
 */
class ScanStagingLogPathTest {
    private lateinit var dir: Path
    private lateinit var dbFile: Path
    private lateinit var stagingFile: Path
    private val logger = LoggerFactory.getLogger(ScanStaging::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-staging-logpath")
        dbFile = dir.resolve("state.db")
        stagingFile = dbFile.resolveSibling(StateDatabase.SCAN_STAGING_FILE_NAME)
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

    private fun bigItems(from: Int, count: Int): List<CloudItem> =
        (from until from + count).map { i ->
            CloudItem(
                id = "uuid-%06d".format(i),
                name = "f$i",
                path = "/dir/$i-" + "x".repeat(2_000),
                size = 1,
                isFolder = false,
                modified = Instant.parse("2026-03-28T12:00:00Z"),
                created = null,
                hash = null,
                mimeType = null,
                parentId = "parent-uuid",
            )
        }

    /** The tries of [ScanStaging]'s open retry loop (its `OPEN_RETRY_PAUSES_MS` has four pauses). */
    private val openTries = 4

    /** Fails the first [failTimes] opens, then opens really: the retry loop's last try must land, as in production. */
    private class FailFirstOpensConnector(private val failTimes: Int) : StateDatabaseConnector by JdbcStateDatabaseConnector {
        private var failed = 0

        override fun open(path: Path?): Connection {
            if (failed < failTimes) {
                failed++
                throw SQLException("the file stays locked")
            }
            return JdbcStateDatabaseConnector.open(path)
        }
    }

    @Test
    fun `an open that keeps failing warns with the staging file hashed and its message only by kind`() {
        ScanStaging(stagingFile, FailFirstOpensConnector(failTimes = openTries), readOnly = false).warmUp()

        val warn = warn()
        assertTrue(warn.contains(LogPath.of(stagingFile)), warn)
        assertFalse(warn.contains(stagingFile.toString()), warn)
        assertFalse(warn.contains("the file stays locked"), warn)
        assertTrue(warn.contains("SQLException"), warn)
    }

    @Test
    fun `an open that keeps failing logs the clear staging file and the message at debug`() {
        ScanStaging(stagingFile, FailFirstOpensConnector(failTimes = openTries), readOnly = false).warmUp()

        val debug = debug()
        assertTrue(debug.contains(stagingFile.toString()), debug)
        assertTrue(debug.contains("the file stays locked"), debug)
    }

    @Test
    fun `a rewrite that fails warns with the staging file hashed and its message only by kind`() {
        val staging = ScanStaging(stagingFile, VacuumRefusingConnector(), readOnly = false)
        staging.warmUp()
        staging.begin("scan-1", initialMarker = null)
        // Staged rows are ~100 bytes: a rewrite asks for 1 MB of free pages, so this stages ~2 MB of them.
        for (page in 0 until 25) staging.persistPage("scan-1", bigItems(page * 800, 800), "page-$page")
        appender.list.clear()

        // The clear frees the staged pages and asks for the rewrite; its VACUUM is refused.
        staging.clear("scan-1", 500) { }

        val warn = warn()
        assertTrue(warn.contains(LogPath.of(stagingFile)), warn)
        assertFalse(warn.contains(stagingFile.fileName.toString()), warn)
        assertFalse(warn.contains("vacuum refused"), warn)
    }

    @Test
    fun `a rewrite that fails logs the clear staging file and the message at debug`() {
        val staging = ScanStaging(stagingFile, VacuumRefusingConnector(), readOnly = false)
        staging.warmUp()
        staging.begin("scan-1", initialMarker = null)
        // Staged rows are ~100 bytes: a rewrite asks for 1 MB of free pages, so this stages ~2 MB of them.
        for (page in 0 until 25) staging.persistPage("scan-1", bigItems(page * 800, 800), "page-$page")
        appender.list.clear()

        staging.clear("scan-1", 500) { }

        val debug = debug()
        assertTrue(debug.contains(stagingFile.fileName.toString()), debug)
        assertTrue(debug.contains("vacuum refused"), debug)
    }

    /** The desktop connector, except that the rewrite's `VACUUM` fails after the pragmas answered. */
    private class VacuumRefusingConnector : StateDatabaseConnector {
        override fun open(path: Path?): Connection {
            val real = JdbcStateDatabaseConnector.open(path)
            return proxy { method, args ->
                val result = method.invoke(real, *args)
                if (method.name == "createStatement") statementProxy(result as Statement) else result
            }
        }

        override fun openReadOnly(path: Path): Connection = JdbcStateDatabaseConnector.openReadOnly(path)

        private fun statementProxy(real: Statement): Statement =
            proxy { method, args ->
                if (method.name == "execute" && args.singleOrNull() == "VACUUM") throw SQLException("vacuum refused")
                method.invoke(real, *args)
            }

        private inline fun <reified T : Any> proxy(crossinline handle: (Method, Array<Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                try {
                    handle(method, args ?: emptyArray())
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as T
    }
}
