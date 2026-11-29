package org.krost.unidrive.telemetry

import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import org.krost.unidrive.http.AttemptOutcome
import org.krost.unidrive.http.RequestAttempt
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.deleteIfExists
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.krost.unidrive.testing.TestScratch

/**
 * The two telemetry writers sleep on their queue until something is due. They polled every 500 ms, so a daemon with
 * nothing to do woke each of them twice a second for ever (a recording of an idle daemon showed both loops among its
 * few samples).
 */
class TelemetryWritersIdleTest {
    private lateinit var dir: Path
    private lateinit var db: Path
    private val opened = mutableListOf<TransferHistory>()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("telemetry-idle-test")
        db = dir.resolve("telemetry.db")
    }

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        runCatching {
            Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { it.deleteIfExists() } }
        }
    }

    private fun open(file: Path = db): TransferHistory = TransferHistory.open("idle", file, HistoryConfig()).also { opened += it }

    private fun attempt(at: Long) =
        RequestAttempt(
            startedAtMs = at,
            provider = "internxt",
            endpointClass = "GET /x",
            method = "GET",
            outcome = AttemptOutcome.OK,
            headersMs = 10,
            totalMs = 20,
            bytesUp = null,
            bytesDown = null,
            retryNo = 0,
            throttled = false,
        )

    @Test
    fun `idle writers do not wake to poll`() {
        val history = open()
        val metrics = history.requestMetrics()
        // A second pair in the same JVM, with the same thread names, kept busy through the recording: its parks end
        // every few hundred ms and must not count for the pair under test.
        val neighbour = open(dir.resolve("neighbour.db"))
        val neighbourMetrics = neighbour.requestMetrics()
        assertTrue(history.flush() && metrics.flush(), "both writers are up and idle")
        val ours = setOf(history.writerThreadId, metrics.writerThreadId)
        val jfr = dir.resolve("idle.jfr")
        Recording().use { recording ->
            recording.enable("jdk.ThreadPark")
            recording.start()
            // A park that began before the recording is never recorded: wake the pair once, so its next park is.
            assertTrue(history.flush() && metrics.flush(), "both writers answer the flush")
            val idleUntil = System.nanoTime() + IDLE_MS * 1_000_000
            while (System.nanoTime() < idleUntil) { // four polls of the old 500 ms each
                assertTrue(neighbour.flush() && neighbourMetrics.flush(), "the neighbour's writers answer")
                Thread.sleep(100)
            }
            // The pair's second wake-up: the parks it began after the first end here, so the recording has them.
            assertTrue(history.flush() && metrics.flush(), "both writers answer the flush")
            recording.stop()
            recording.dump(jfr)
        }

        val parks =
            RecordingFile
                .readAllEvents(jfr)
                .filter { it.eventType.name == "jdk.ThreadPark" && it.thread?.javaThreadId in ours }
        assertEquals(ours, parks.mapNotNull { it.thread?.javaThreadId }.toSet(), "the recording saw both writers park")
        val wakeups = parks.filter { it.duration.toMillis() < IDLE_MS }.map { "${it.thread?.javaName} ${it.duration}" }
        assertEquals(emptyList(), wakeups, "a park shorter than the idle window is a wake-up: an idle writer parks from flush to flush")
    }

    @Test
    fun `minutes waiting for a roll-up are rolled up when the interval falls due, with an idle queue`() {
        val history = open()
        val metrics = history.requestMetrics(RequestMetricsConfig(rollupIntervalMs = 300))
        metrics.record(attempt(at = 1_700_000_000_000L))

        val deadline = System.nanoTime() + 10_000_000_000L
        while (rollupRows() == 0) {
            if (System.nanoTime() > deadline) fail("the writer slept past the roll-up interval")
            Thread.sleep(20)
        }
    }

    private fun rollupRows(): Int =
        DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM request_rollups").use {
                    it.next()
                    it.getInt(1)
                }
            }
        }

    private companion object {
        const val IDLE_MS = 2_200L
    }
}
