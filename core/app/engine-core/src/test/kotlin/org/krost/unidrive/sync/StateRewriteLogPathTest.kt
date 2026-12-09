package org.krost.unidrive.sync

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `engine-core` group): the rewrite-failure WARN of [StateRewrite] names the state database only as its
 * `LogPath` hash — its second argument was `e.message`, which carries the file name again. The clear path and the
 * message stay on the DEBUG line beside it. The tests run on whatever key the process holds, which is enough to
 * prove the hash within one process.
 */
class StateRewriteLogPathTest {
    private lateinit var tmp: Path
    private lateinit var db: StateDatabase
    private val logger = LoggerFactory.getLogger(StateDatabase::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun setUp() {
        tmp = TestScratch.directory("unidrive-state-rewrite-logpath")
        db = StateDatabase(tmp.resolve("state.db"))
        db.initialize()
        appender.start()
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
        db.close()
        tmp.toFile().deleteRecursively()
    }

    private fun entry(path: String): SyncEntry =
        SyncEntry(
            path = path,
            remoteId = "id-$path",
            remoteHash = "hash-$path",
            remoteSize = 3_000,
            remoteModified = Instant.parse("2026-03-28T12:00:00Z"),
            localMtime = 1_711_627_200_000,
            localSize = 3_000,
            isFolder = false,
            isPinned = false,
            isHydrated = false,
            lastSynced = Instant.parse("2026-03-01T00:00:00Z"),
        )

    // Rows with long paths land one per page; deleting most of them leaves more than a quarter of the pages free, so
    // the rewrite (which the refusing connection fails) is reached at all.
    private fun seedFreePages() {
        for (i in 0 until 200) db.upsertEntry(entry("/dir/$i-" + "x".repeat(2_000) + ".txt"))
        for (i in 50 until 200) db.deleteEntry("/dir/$i-" + "x".repeat(2_000) + ".txt")
    }

    private fun refusingConnection(): Connection =
        java.lang.reflect.Proxy.newProxyInstance(
            java.lang.ClassLoader.getSystemClassLoader(),
            arrayOf(Connection::class.java),
        ) { _, method, _ ->
            if (method.name == "createStatement") throw SQLException("vacuum refused")
            error("unexpected call: $method")
        } as Connection

    @Test
    fun `a failed rewrite warns with the database hashed and its message only by kind`() {
        seedFreePages()

        val rewritten = StateRewrite.rewrite(db, refusingConnection(), clearStatements = {}, usableSpace = { Long.MAX_VALUE }, whenText = "now")

        assertFalse(rewritten)
        val warn = appender.list.first { it.level == Level.WARN }.formattedMessage
        assertTrue(warn.contains(LogPath.of(db.file)), warn)
        assertFalse(warn.contains(db.file.toString()), warn)
        assertFalse(warn.contains("vacuum refused"), warn)
    }

    @Test
    fun `a failed rewrite logs the clear database and the message at debug`() {
        seedFreePages()

        StateRewrite.rewrite(db, refusingConnection(), clearStatements = {}, usableSpace = { Long.MAX_VALUE }, whenText = "now")

        val debug = appender.list.first { it.level == Level.DEBUG }.formattedMessage
        assertTrue(debug.contains(db.file.toString()), debug)
        assertTrue(debug.contains("vacuum refused"), debug)
    }
}
