package org.krost.unidrive.sync.audit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

class AuditLogTest {
    private lateinit var dir: Path

    @AfterTest
    fun cleanup() {
        if (::dir.isInitialized) {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `UD-113 emits one JSONL entry per emit call to date-stamped file`() {
        dir = TestScratch.directory("audit-")
        val fixedDay = Instant.parse("2026-05-03T19:00:00Z")
        val log = AuditLog(dir, profileName = "inxt_test", clock = { fixedDay })

        log.emit("Upload", "/Documents/a.txt", result = "success", size = 1234, newHash = "abc")
        log.emit("Delete", "/Documents/old.txt", result = "success", size = 99, oldHash = "def")
        log.emit("Move", "/Documents/new.txt", result = "success", fromPath = "/Documents/older.txt", oldHash = "def", newHash = "def")

        val file = dir.resolve("audit-2026-05-03.jsonl")
        assertTrue(Files.exists(file), "audit file should exist at $file")
        val lines = Files.readAllLines(file)
        assertEquals(3, lines.size)

        val entry0 = Json.parseToJsonElement(lines[0]) as JsonObject
        assertEquals("Upload", entry0["action"]!!.jsonPrimitive.content)
        assertEquals("/Documents/a.txt", entry0["path"]!!.jsonPrimitive.content)
        assertEquals("success", entry0["result"]!!.jsonPrimitive.content)
        assertEquals("1234", entry0["size"]!!.jsonPrimitive.content)
        assertEquals("abc", entry0["newHash"]!!.jsonPrimitive.content)
        assertEquals("inxt_test", entry0["profile"]!!.jsonPrimitive.content)
        assertEquals(fixedDay.toString(), entry0["ts"]!!.jsonPrimitive.content)

        val entry2 = Json.parseToJsonElement(lines[2]) as JsonObject
        assertEquals("Move", entry2["action"]!!.jsonPrimitive.content)
        assertEquals("/Documents/older.txt", entry2["fromPath"]!!.jsonPrimitive.content)
    }

    @Test
    fun `#1060 a failure result quoting a pre-authenticated URL is written without its query`() {
        dir = TestScratch.directory("audit-")
        val log = AuditLog(dir, profileName = "p", clock = { Instant.parse("2026-05-03T19:00:00Z") })

        log.emit(
            "Download",
            "/a.txt",
            result = "failed:HttpRequestTimeoutException: Request timeout has expired [url=https://x/y?tempauth=SECRET, request_timeout=600000 ms]",
        )

        val text = Files.readString(dir.resolve("audit-2026-05-03.jsonl"))
        assertFalse("SECRET" in text, text)
        assertTrue("[url=https://x/y?<redacted>, request_timeout=600000 ms]" in text, text)
    }

    @Test
    fun `UD-113 rotates filename across UTC day boundary`() {
        dir = TestScratch.directory("audit-")
        var now = Instant.parse("2026-05-03T23:59:59Z")
        val log = AuditLog(dir, profileName = "p1", clock = { now })

        log.emit("Upload", "/late.txt", result = "success")
        now = Instant.parse("2026-05-04T00:00:01Z")
        log.emit("Upload", "/early.txt", result = "success")

        val day1 = dir.resolve("audit-2026-05-03.jsonl")
        val day2 = dir.resolve("audit-2026-05-04.jsonl")
        assertTrue(Files.exists(day1) && Files.exists(day2), "both day files should exist")
        assertEquals(1, Files.readAllLines(day1).size)
        assertEquals(1, Files.readAllLines(day2).size)
    }

    @Test
    fun `UD-113 emit swallows IO errors (does not throw past the call site)`() {
        dir = TestScratch.directory("audit-")
        // Make the dir read-only by deleting it after init — emit should fail silently.
        val log = AuditLog(dir, profileName = "p1")
        dir.toFile().deleteRecursively()
        // Should NOT throw — sync engine must never be blocked by audit-log failures.
        log.emit("Upload", "/x.txt", result = "success")
    }

    // The WARN is followed by a DEBUG line with the clear path (#1161); only the WARNs are the episodes.
    private fun warnings(appender: ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>) =
        appender.list.count { it.level == ch.qos.logback.classic.Level.WARN }

    // #780: an unwritable audit log used to warn on EVERY emit (a full disk floods the log with one WARN per
    // event, the flood the failure journal's helper of #778 does not make). One WARN per failure episode of the
    // day file: the next write errors are silent until a write succeeds again, and the episode after a recovery
    // is reported afresh.
    @Test
    fun `an unwritable audit log warns once per episode, not once per entry`() {
        dir = TestScratch.directory("audit-")
        val logger = org.slf4j.LoggerFactory.getLogger(AuditLog::class.java) as ch.qos.logback.classic.Logger
        val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            val log = AuditLog(dir, profileName = "p1", clock = { Instant.parse("2026-05-03T19:00:00Z") })
            val auditFile = dir.resolve("audit-2026-05-03.jsonl")

            Files.createDirectories(auditFile) // a directory where the file belongs
            repeat(5) { log.emit("Upload", "/x.txt", result = "success") }
            assertEquals(1, warnings(appender), appender.list.joinToString { it.formattedMessage })

            Files.delete(auditFile) // the log is writable again
            log.emit("Upload", "/x.txt", result = "success")
            assertEquals(1, warnings(appender), "the recovery is silent and the file is written")
            assertEquals(1, Files.readAllLines(auditFile).size)

            Files.delete(auditFile)
            Files.createDirectories(auditFile) // a new failure after a recovery: a new episode
            repeat(3) { log.emit("Upload", "/x.txt", result = "success") }
            assertEquals(2, warnings(appender), appender.list.joinToString { it.formattedMessage })
            val warn = appender.list.first { it.level == ch.qos.logback.classic.Level.WARN }.formattedMessage
            assertFalse(auditFile.fileName.toString() in warn, "the WARN names the file by hash: $warn")
            assertTrue(org.krost.unidrive.io.LogPath.of(auditFile) in warn, warn)
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }
}
