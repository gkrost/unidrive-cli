package org.krost.unidrive.sync

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CloudItem
import org.krost.unidrive.io.LogPath
import org.krost.unidrive.sync.model.ConflictPolicy
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #1351, recommendation B: a failed download leaves a 0-byte stand-in at the path, and the engine says so —
 * the not-hydrated row (its own records), the WARN and the summary (the user's log) name it a stand-in, not
 * the file. A permanent failure writes no stand-in: its row is quarantined, nothing will fill it.
 */
class DownloadStandInTest {
    private lateinit var syncRoot: Path
    private lateinit var provider: FakeCloudProvider
    private lateinit var db: StateDatabase
    private lateinit var appender: ListAppender<ILoggingEvent>

    @BeforeTest
    fun setUp() {
        syncRoot = TestScratch.directory("unidrive-standin-test")
        provider = FakeCloudProvider()
        db = StateDatabase(TestScratch.directory("unidrive-standin-db").resolve("state.db"))
        db.initialize()
        val logger = LoggerFactory.getLogger(SyncEngine::class.java) as Logger
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        (LoggerFactory.getLogger(SyncEngine::class.java) as Logger).detachAppender(appender)
        appender.stop()
        db.close()
    }

    @Test
    fun `a failed download warns that a 0-byte stand-in is left at the path and the next pass retries`() =
        runTest {
            stagedDownloadFails()
            engine().syncOnce()

            val warn = warnLine("Download failed for")
            assertTrue(warn.contains("left a 0-byte stand-in at the path; the next pass retries"), warn)
            // #1161: the WARN was touched, so it names the cloud path only as its LogPath hash.
            assertTrue(warn.contains(LogPath.of("/later.bin")), warn)
            assertFalse(warn.contains("/later.bin"), warn)
        }

    @Test
    fun `the summary counts the stand-in a failed download left`() =
        runTest {
            stagedDownloadFails()
            var counts: Map<String, Int> = emptyMap()
            engine(
                object : ProgressReporter by ProgressReporter.Silent {
                    override fun onSyncComplete(
                        downloaded: Int,
                        uploaded: Int,
                        conflicts: Int,
                        durationMs: Long,
                        actionCounts: Map<String, Int>,
                        failed: Int,
                    ) {
                        counts = actionCounts
                    }
                },
            ).syncOnce()

            assertEquals(1, counts["stand-in"], "the summary counts the stand-in: $counts")
        }

    @Test
    fun `a permanent download failure leaves no stand-in at the path`() =
        runTest {
            provider.deltaItems = listOf(cloudItem("/dead.txt", size = 100))
            provider.files["/dead.txt"] = ByteArray(100)
            provider.permanentDownloadFailurePaths.add("/dead.txt")
            engine().syncOnce()

            assertFalse(Files.exists(syncRoot.resolve("dead.txt")), "nothing is left at the path: nothing will fill it")
            val row = db.getEntry("/dead.txt")
            assertNotNull(row, "the row exists")
            assertTrue(row.downloadQuarantined, "the row is quarantined: the retry waits for a change in the cloud")
        }

    private fun stagedDownloadFails() {
        provider.deltaItems = listOf(cloudItem("/later.bin"))
        provider.files["/later.bin"] = ByteArray(10)
        provider.downloadFailCount = 1
    }

    private fun engine(reporter: ProgressReporter = ProgressReporter.Silent): SyncEngine =
        SyncEngine(
            provider = provider,
            db = db,
            syncRoot = syncRoot,
            conflictPolicy = ConflictPolicy.KEEP_BOTH,
            reporter = reporter,
        )

    private fun warnLine(prefix: String): String =
        appender.list
            .firstOrNull { it.level.levelStr == "WARN" && it.formattedMessage.startsWith(prefix) }
            ?.formattedMessage
            ?: error("no WARN starting '$prefix'; got ${appender.list.map { "${it.level}: ${it.formattedMessage}" }}")

    private fun cloudItem(
        path: String,
        size: Long = 10,
    ): CloudItem =
        CloudItem(
            id = "id-$path",
            name = path.substringAfterLast("/"),
            path = path,
            size = size,
            isFolder = false,
            modified = null,
            created = null,
            hash = null,
            mimeType = null,
        )
}
