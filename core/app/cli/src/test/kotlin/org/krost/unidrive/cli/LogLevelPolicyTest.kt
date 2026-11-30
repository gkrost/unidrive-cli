package org.krost.unidrive.cli

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.read.ListAppender
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/** gkrost/unidrive-cli#37: one named test per invariant of the log-level policy of the shipped logback.xml. */
class LogLevelPolicyTest {
    private val requestLogger = "org.krost.unidrive.http.RequestId"

    /** The shipped logback.xml, its log folder in [dir] and its level definer replaced by the fixed [level] (an env var cannot be set in a test). */
    private fun shipped(
        dir: Path,
        level: String?,
    ): LoggerContext {
        val xml = javaClass.classLoader.getResourceAsStream("logback.xml")!!.use { String(it.readBytes(), Charsets.UTF_8) }
        val config =
            xml
                .replace(Regex("""<property name="LOG_DIR"[^>]*/>"""), """<property name="LOG_DIR" value="${dir.toString().replace('\\', '/')}"/>""")
                .let { if (level == null) it else it.replace(Regex("""<define name="UNIDRIVE_LEVEL"[^>]*/>"""), """<property name="UNIDRIVE_LEVEL" value="$level"/>""") }
        assertNotEquals(xml, config, "precondition: the shipped file was rewritten")
        val context = LoggerContext().also { it.setMDCAdapter(LogbackMDCAdapter()) }
        JoranConfigurator().also { it.context = context }.doConfigure(ByteArrayInputStream(config.toByteArray(Charsets.UTF_8)))
        return context
    }

    private fun text(
        dir: Path,
        prefix: String,
    ): String =
        Files.list(dir).use { s ->
            s.toList().filter { it.fileName.toString().let { n -> n.startsWith(prefix) && n.endsWith(".log") } }.joinToString("\n") { Files.readString(it) }
        }

    @Test
    fun `each value of UNIDRIVE_LOG_LEVEL maps to its level, in any case`() {
        assertEquals("WARN", LogLevelPolicy.resolve("warn"))
        assertEquals("INFO", LogLevelPolicy.resolve("info"))
        assertEquals("DEBUG", LogLevelPolicy.resolve("debug"))
        assertEquals("DEBUG", LogLevelPolicy.resolve("DeBuG"))
        assertEquals("WARN", LogLevelPolicy.resolve(" WARN "))
        assertEquals("INFO", LogLevelPolicy.resolve(null), "unset is the default")
        assertEquals("INFO", LogLevelPolicy.resolve("  "), "blank is the default")
    }

    @Test
    fun `the Definer of the shipped logback xml is loaded by Joran and sets the level from the environment`() {
        val dir = TestScratch.directory("unidrive-loglevel")
        try {
            val context = shipped(dir, null)
            val expected = Level.toLevel(LogLevelPolicy.resolve(System.getenv(LogLevelPolicy.ENV)))
            assertEquals(expected, context.getLogger("org.krost.unidrive").level, "the unmodified define element resolved")
            context.stop()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a request WARN stays in the engine log and the profile log and out of requests log at every level`() {
        val dir = TestScratch.directory("unidrive-loglevel")
        try {
            for (value in listOf("WARN", "INFO", "DEBUG")) {
                val context = shipped(dir, value)
                context.getLogger(requestLogger).warn("shared-warn-$value req=XYZ abandoned")
                context.stop()
                assertTrue("shared-warn-$value" in text(dir, "unidrive."), "engine log keeps the request WARN at $value")
                assertFalse("shared-warn-$value" in text(dir, "requests."), "requests.log takes no WARN at $value")

                val owned = shipped(dir, value)
                LogOwnership.claim(owned, dir, "r$value")
                owned.getLogger(requestLogger).warn("owned-warn-$value")
                owned.getLogger(requestLogger).debug("owned-debug-$value")
                owned.stop()
                val own = text(dir, "unidrive-r$value")
                assertTrue("owned-warn-$value" in own, "profile log keeps the request WARN at $value")
                assertFalse("owned-debug-$value" in own, "profile log takes no request DEBUG line at $value")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `the shipped config puts the engine loggers at the policy level`() {
        val dir = TestScratch.directory("unidrive-loglevel")
        try {
            for ((value, level) in mapOf("WARN" to Level.WARN, "INFO" to Level.INFO, "DEBUG" to Level.DEBUG)) {
                val context = shipped(dir, value)
                assertEquals(level, context.getLogger("org.krost.unidrive").level, "UNIDRIVE_LOG_LEVEL=$value")
                context.stop()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `an unknown value is INFO and says so in one warning line`() {
        assertEquals("INFO", LogLevelPolicy.resolve("verbose"))
        val context = LoggerContext()
        val list = ListAppender<ILoggingEvent>().also { it.context = context; it.start() }
        val log = context.getLogger("org.krost.unidrive.cli.Main").also { it.addAppender(list) }
        LogLevelPolicy.warnIfUnknown(log, "verbose")
        assertEquals(1, list.list.size)
        assertEquals(Level.WARN, list.list[0].level)
        assertTrue("UNIDRIVE_LOG_LEVEL='verbose'" in list.list[0].formattedMessage, list.list[0].formattedMessage)
        listOf(null, "", " ", "debug", "INFO", "warn").forEach { LogLevelPolicy.warnIfUnknown(log, it) }
        assertEquals(1, list.list.size, "an unset, blank or valid value warns about nothing")
    }

    @Test
    fun `requests log gets no request line at INFO and the request line at DEBUG`() {
        val dir = TestScratch.directory("unidrive-loglevel")
        try {
            val info = shipped(dir, "INFO")
            info.getLogger(requestLogger).debug("→ req=ABC GET https://example.test/a")
            info.getLogger("org.krost.unidrive.test").info("engine-line-info")
            info.stop()
            assertEquals("", text(dir, "requests."), "nothing in requests.log at INFO")
            assertFalse("req=ABC" in text(dir, "unidrive."), "a request line is not in the engine log")

            val debug = shipped(dir, "DEBUG")
            debug.getLogger(requestLogger).debug("→ req=ABC GET https://example.test/a")
            debug.getLogger("org.krost.unidrive.test").debug("engine-line-debug")
            debug.stop()
            assertTrue("req=ABC GET" in text(dir, "requests."), "the request line is in requests.log at DEBUG")
            assertFalse("req=ABC" in text(dir, "unidrive."), "a request line stays out of the engine log at DEBUG too")
            assertTrue("engine-line-debug" in text(dir, "unidrive."), "other DEBUG lines reach the engine log at DEBUG")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `the profile log follows the level policy`() {
        val dir = TestScratch.directory("unidrive-loglevel")
        try {
            for ((value, debugExpected) in listOf("INFO" to false, "DEBUG" to true, "WARN" to false)) {
                val context = shipped(dir, value)
                LogOwnership.claim(context, dir, "p$value")
                val log = context.getLogger("org.krost.unidrive.test")
                log.debug("D-line")
                log.info("I-line")
                log.warn("W-line")
                context.stop()
                val owned = text(dir, "unidrive-p$value")
                assertEquals(debugExpected, "D-line" in owned, "debug line at $value")
                assertEquals(value != "WARN", "I-line" in owned, "info line at $value")
                assertTrue("W-line" in owned, "warn line at $value")
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
