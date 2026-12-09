package org.krost.unidrive.hydration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.auth.CredentialData
import org.krost.unidrive.auth.CredentialLockedException
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.auth.CredentialProtectors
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
 * #1161 (S7, `hydration` group): the stored-sweep WARN lines name the sweep file — an owner-only file in the profile
 * folder, a local path — only as their `LogPath` hash; the clear path and the detail stay on the DEBUG line beside
 * each ([DeleteSweepAuthorizations.sweepStoreWarn]). One representative branch per failure class is proven here; the
 * guard's baseline rows for the whole family are gone. Sites whose argument is the write failure itself (the cause's
 * text can carry the path) keep only its kind at WARN — the same D2 discipline, proven by the sweep-remove test below.
 */
class DeleteSweepLogPathTest {
    private lateinit var dir: Path
    private lateinit var file: Path
    private lateinit var appender: ListAppender<ILoggingEvent>
    private val logger = LoggerFactory.getLogger(DeleteSweepAuthorizations::class.java) as Logger

    /** A protector that refuses every decode: the record was sealed under a key this engine does not hold. */
    private class RefusingDecoder : CredentialProtector by CredentialProtectors.sealableAtRestDefault() {
        override fun decode(
            id: String,
            stored: String,
        ): CredentialData = throw CredentialLockedException("sealed under another vault (test stand-in)")
    }

    /** A protector that seals nothing and passes everything through: the pre-sealing shape. */
    private class PlainProtector : CredentialProtector {
        override fun protect(
            id: String,
            plaintext: String,
        ): String = plaintext

        override fun decode(
            id: String,
            stored: String,
        ): CredentialData = CredentialData(stored, protected = false)

        override fun delete(id: String) = Unit
    }

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("delete-sweep-logpath-test")
        file = dir.resolve("deletes.sweep")
        appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        logger.detachAppender(appender)
        appender.stop()
        dir.toFile().deleteRecursively()
    }

    private fun itemJson(path: String): String = """{"op":"unlink","path":"$path"}"""

    private fun hashOf(path: String): String =
        DeleteSweepAuthorizations.itemsHashOf(listOf(Json.parseToJsonElement(itemJson(path))))

    /** The WARN and the DEBUG line the store logged, matched by [marker]. */
    private fun line(
        level: Level,
        marker: String,
    ): String = appender.list.first { it.level == level && it.formattedMessage.contains(marker) }.formattedMessage

    private fun clear() {
        appender.list.clear()
    }

    // ── the file cannot be read ────────────────────────────────────────────────────────────────

    @Test
    fun `an_unreadable_sweep_file_warns_with_the_file_hash_and_no_clear_path`() {
        Files.createDirectory(file)
        Files.writeString(file.resolve("child"), "x")

        DeleteSweepAuthorizations(file, sealer = PlainProtector())

        val warn = line(Level.WARN, "cannot be read")
        assertTrue(warn.contains(LogPath.of(file)), warn)
        assertFalse(warn.contains(file.toString()), warn)
    }

    @Test
    fun `an_unreadable_sweep_file_logs_the_file_at_debug`() {
        Files.createDirectory(file)
        Files.writeString(file.resolve("child"), "x")

        DeleteSweepAuthorizations(file, sealer = PlainProtector())

        assertTrue(line(Level.DEBUG, "cannot be read").contains(file.toString()))
    }

    // ── the record does not open ───────────────────────────────────────────────────────────────

    @Test
    fun `an_unopenable_sweep_record_warns_with_the_file_hash_and_no_clear_path`() {
        Files.writeString(file, "garbage")

        DeleteSweepAuthorizations(file, sealer = RefusingDecoder())

        val warn = line(Level.WARN, "does not open")
        assertTrue(warn.contains(LogPath.of(file)), warn)
        assertFalse(warn.contains(file.toString()), warn)
    }

    @Test
    fun `an_unopenable_sweep_record_logs_the_file_and_the_kind_at_debug`() {
        Files.writeString(file, "garbage")

        DeleteSweepAuthorizations(file, sealer = RefusingDecoder())

        val debug = line(Level.DEBUG, "does not open")
        assertTrue(debug.contains(file.toString()), debug)
        assertTrue(debug.contains("CredentialLockedException"), debug)
    }

    // ── the record holds no usable record ──────────────────────────────────────────────────────

    @Test
    fun `a_sweep_file_without_a_record_warns_with_the_file_hash_and_no_clear_path`() {
        Files.writeString(file, "not json at all")

        DeleteSweepAuthorizations(file, sealer = PlainProtector())

        val warn = line(Level.WARN, "holds no record")
        assertTrue(warn.contains(LogPath.of(file)), warn)
        assertFalse(warn.contains(file.toString()), warn)
    }

    @Test
    fun `a_sweep_file_without_a_record_logs_the_file_at_debug`() {
        Files.writeString(file, "not json at all")

        DeleteSweepAuthorizations(file, sealer = PlainProtector())

        assertTrue(line(Level.DEBUG, "holds no record").contains(file.toString()))
    }

    // ── the stored sweep cannot be removed (the failure's text can carry the path) ─────────────

    @Test
    fun `an_undeletable_stored_sweep_warns_with_neither_the_file_nor_its_failure_text`() {
        val store = DeleteSweepAuthorizations(file)
        val sweepId = beginOne(store)
        // The stored record's place now holds a non-empty folder: deleteIfExists fails, its message names the path.
        Files.deleteIfExists(file)
        Files.createDirectory(file)
        Files.writeString(file.resolve("child"), "x")
        clear()

        store.cancelVerb("""{"sweep_id":"$sweepId"}""")

        val warn = line(Level.WARN, "cannot be removed")
        assertFalse(warn.contains(file.toString()), warn)
    }

    @Test
    fun `an_undeletable_stored_sweep_logs_the_file_and_the_failure_at_debug`() {
        val store = DeleteSweepAuthorizations(file)
        val sweepId = beginOne(store)
        Files.deleteIfExists(file)
        Files.createDirectory(file)
        Files.writeString(file.resolve("child"), "x")
        clear()

        store.cancelVerb("""{"sweep_id":"$sweepId"}""")

        val debug = line(Level.DEBUG, "cannot be removed")
        assertTrue(debug.contains(file.toString()), debug)
    }

    private fun beginOne(store: DeleteSweepAuthorizations): String {
        val beginReply = store.beginVerb("""{"count":1,"items_hash":"${hashOf("/a.txt")}"}""")
        assertTrue(beginReply.contains("\"ok\":true"), "begin refused: $beginReply")
        val sweepId = Json.parseToJsonElement(beginReply).jsonObject.getValue("sweep_id").jsonPrimitive.content
        val addReply = store.addVerb("""{"sweep_id":"$sweepId","items":[${itemJson("/a.txt")}]}""")
        assertTrue(addReply.contains("\"sealed\":true"), "add refused: $addReply")
        return sweepId
    }
}
