package org.krost.unidrive.hydration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.NameRefusedException
import org.krost.unidrive.ProviderException
import org.krost.unidrive.io.LogPath
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 (S7, `hydration` group): the [HydrationImpl] WARN lines name a path only as its `LogPath` hash and carry no
 * exception text; the clear path and the full reason stay on the DEBUG line beside each WARN (D2). One representative
 * site per shape is proven here end-to-end over [HydrationTestEnv] — the exhausted-rounds offer (a bare cloud path),
 * the transient mkdir retry (path plus the failure's message), and the name-refused upload (path plus `err.message`,
 * which embeds the refused name) — and the module-wide scan test pins the DEBUG twin of every converted site. The
 * guard's deleted baseline rows keep the rest from coming back with a clear path.
 */
class HydrationImplLogPathTest {
    private lateinit var appender: ListAppender<ILoggingEvent>
    private val logger = LoggerFactory.getLogger(HydrationImpl::class.java) as Logger
    private val path = "/docs/report.txt"

    @BeforeTest
    fun setUp() {
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
    }

    private fun line(
        level: Level,
        marker: String,
    ): String = appender.list.first { it.level == level && it.formattedMessage.contains(marker) }.formattedMessage

    private fun HydrationTestEnv.pendingFile(content: String) {
        stateDb.insertCreatedRow(path)
        val cache = syncEngine.resolveCachePath(path)
        Files.createDirectories(cache.parent)
        Files.writeString(cache, content)
    }

    private fun HydrationTestEnv.submit() = kotlinx.coroutines.runBlocking {
        hydration.openForWrite("conn1", "h1", path, syncEngine.resolveCachePath(path))
    }

    // ── the exhausted upload's offer: the cloud path only as its hash ──────────────────────────

    @Test
    fun `an_upload_exhausting_every_round_warns_with_the_path_hash_and_no_clear_path`() = runTest {
        val env = HydrationTestEnv(
            recoveryUploadScope = this,
            maxUploadAttempts = 2,
            uploadRetryDelaysMs = listOf(1L),
            exhaustedRetryDelaysMs = listOf(60_000L, 120_000L, 240_000L),
        )
        env.pendingFile("outage")
        env.syncEngine.failUploads(1_000)

        assertIs<OpenResult.Ok>(env.submit())
        advanceUntilIdle()

        val warn = line(Level.WARN, "failed in 3 rounds")
        assertTrue(warn.contains(LogPath.of(path)), warn)
        assertFalse(warn.contains(path), warn)
    }

    @Test
    fun `an_upload_exhausting_every_round_logs_the_path_at_debug`() = runTest {
        val env = HydrationTestEnv(
            recoveryUploadScope = this,
            maxUploadAttempts = 2,
            uploadRetryDelaysMs = listOf(1L),
            exhaustedRetryDelaysMs = listOf(60_000L, 120_000L, 240_000L),
        )
        env.pendingFile("outage")
        env.syncEngine.failUploads(1_000)

        assertIs<OpenResult.Ok>(env.submit())
        advanceUntilIdle()

        assertTrue(line(Level.DEBUG, "failed in 3 rounds").contains(path))
    }

    // ── the transient mkdir retry: path and failure kind at WARN ───────────────────────────────

    @Test
    fun `a_transient_mkdir_failure_warns_with_the_path_hash_and_neither_the_clear_path_nor_the_message`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        env.providerForTest.onCreateFolder = { _ ->
            if (attempts.incrementAndGet() == 1) throw ProviderException("Create folder failed: 502 Bad Gateway", httpStatus = 502)
        }

        env.hydration.mkdir("/p")

        val warn = line(Level.WARN, "mkdir attempt 1/")
        assertTrue(warn.contains(LogPath.of("/p")), warn)
        assertFalse(warn.contains("for /p:"), warn)
        assertFalse(warn.contains("502 Bad Gateway"), warn)
    }

    @Test
    fun `a_transient_mkdir_failure_logs_the_path_and_the_message_at_debug`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        env.providerForTest.onCreateFolder = { _ ->
            if (attempts.incrementAndGet() == 1) throw ProviderException("Create folder failed: 502 Bad Gateway", httpStatus = 502)
        }

        env.hydration.mkdir("/p")

        val debug = line(Level.DEBUG, "mkdir attempt 1/")
        assertTrue(debug.contains("/p"), debug)
        assertTrue(debug.contains("502 Bad Gateway"), debug)
    }

    // ── the name-refused upload: the refusal's message names the sibling, the WARN must not ────

    @Test
    fun `a_name_refused_upload_warns_with_the_path_hash_and_neither_the_clear_path_nor_the_message`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.pendingFile("edit")
        env.syncEngine.failUploadsWith(1, NameRefusedException("409 similar_name with $path", sibling = "/docs/report-1.txt"))

        assertIs<OpenResult.Ok>(env.submit())
        advanceUntilIdle()
        runCurrent()

        val warn = line(Level.WARN, "refused by the drive by its name")
        assertTrue(warn.contains(LogPath.of(path)), warn)
        assertFalse(warn.contains(path), warn)
        assertFalse(warn.contains("similar_name with"), warn)
        assertFalse(warn.contains("report-1.txt"), warn)
    }

    @Test
    fun `a_name_refused_upload_logs_the_path_and_the_refusal_at_debug`() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.pendingFile("edit")
        env.syncEngine.failUploadsWith(1, NameRefusedException("409 similar_name with $path", sibling = "/docs/report-1.txt"))

        assertIs<OpenResult.Ok>(env.submit())
        advanceUntilIdle()
        runCurrent()

        val debug = line(Level.DEBUG, "refused by the drive by its name")
        assertTrue(debug.contains(path), debug)
        assertTrue(debug.contains("similar_name"), debug)
    }

    // ── the staged upload copy a delete could not discard: the WARN is rendered in full ────────

    @Test
    fun `a_staged_copy_that_could_not_be_discarded_warns_with_its_hash_and_no_unfilled_placeholder`() = runTest {
        val env = HydrationTestEnv()
        env.stateDb.insertUnhydratedEntry("/pending.txt", remoteSize = 5, remoteId = null)
        env.providerForTest.discardFailure = IOException("disk full")

        env.hydration.unlink("/pending.txt")

        val warn = line(Level.WARN, "could not discard the staged upload copy")
        assertTrue(env.providerForTest.discardedStagedUploads.size == 1, "the discard was asked once")
        assertTrue(warn.contains(LogPath.of("/pending.txt")), warn)
        assertFalse(warn.contains("{}"), "every placeholder of the line is filled: $warn")
        assertFalse(warn.contains("disk full"), warn)
    }
}
