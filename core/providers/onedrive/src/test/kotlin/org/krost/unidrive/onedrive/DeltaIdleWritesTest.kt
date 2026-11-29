package org.krost.unidrive.onedrive

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#1082 / #1087: what a delta poll leaves on the disk and in the log when nothing changed. */
class DeltaIdleWritesTest {
    private val deltaBody = """{"value":[],"@odata.deltaLink":"https://graph.microsoft.com/v1.0/me/drive/root/delta?token=NEXT"}"""

    private fun service(
        tokenDir: java.nio.file.Path,
        now: () -> java.time.Instant = java.time.Instant::now,
        body: String = deltaBody,
    ) =
        GraphApiService(
            config = OneDriveConfig(tokenPath = tokenDir),
            httpClient =
                HttpClient(
                    MockEngine { _ -> respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) },
                ),
            deltaSeenNow = now,
            tokenProvider = { _, _ -> "test-token" },
        )

    @Test
    fun `the cursor tail is never logged`() =
        runTest {
            val cursor = "https://graph.microsoft.com/v1.0/me/drive/root/delta?token=SECRETCURSORTAILabcdefghijklmnopqrstuvwxyz0123456789"
            val logger = LoggerFactory.getLogger(GraphApiService::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val previous = logger.level
            logger.level = Level.TRACE
            logger.addAppender(appender)
            try {
                val service = service(TestScratch.directory("delta-log"))
                service.getDelta(link = cursor)
                service.close()
            } finally {
                logger.detachAppender(appender)
                logger.level = previous
            }

            val lines = appender.list.map { it.formattedMessage }
            assertTrue(lines.isNotEmpty(), "the logger was captured")
            assertFalse(
                lines.any { it.contains("SECRETCURSORTAIL") || it.contains("0123456789") || it.contains("token=") },
                "a delta log line carries part of the cursor: $lines",
            )
        }

    @Test
    fun `the cursor tail is never logged when a delta page does not decode`() =
        runTest {
            val cursor = "https://graph.microsoft.com/v1.0/me/drive/root/delta?token=SECRETCURSORTAILabcdefghijklmnopqrstuvwxyz0123456789"
            val logger = LoggerFactory.getLogger(GraphApiService::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                val service = service(TestScratch.directory("delta-log"), body = "not json")
                runCatching { service.getDelta(link = cursor) }
                service.close()
            } finally {
                logger.detachAppender(appender)
            }

            val lines = appender.list.map { it.formattedMessage }
            assertTrue(lines.any { it.contains("parse failed") }, "the failure was logged: $lines")
            assertFalse(lines.any { it.contains("SECRETCURSORTAIL") || it.contains("token=") }, "a log line carries part of the cursor: $lines")
        }

    @Test
    fun `a delta poll writes delta_last_seen once for passes within one hour`() =
        runTest {
            val tokenDir = TestScratch.directory("delta-writes")
            val service = service(tokenDir, now = { java.time.Instant.parse("2026-11-29T10:15:30Z") })
            val stamp = tokenDir.resolve("delta_last_seen")

            service.getDelta(link = "https://graph.microsoft.com/v1.0/me/drive/root/delta?token=A")
            val first = Files.getLastModifiedTime(stamp)
            val content = Files.readString(stamp)
            Files.setLastModifiedTime(stamp, java.nio.file.attribute.FileTime.fromMillis(first.toMillis() - 86_400_000L))
            val marked = Files.getLastModifiedTime(stamp)
            service.getDelta(link = "https://graph.microsoft.com/v1.0/me/drive/root/delta?token=A")
            service.getDelta(link = "https://graph.microsoft.com/v1.0/me/drive/root/delta?token=A")

            assertEquals(marked, Files.getLastModifiedTime(stamp), "the stamp was rewritten by a later pass of the same hour")
            assertEquals(content, Files.readString(stamp))
            service.close()
        }
}
