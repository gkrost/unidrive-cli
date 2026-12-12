package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.MAX_PENDING_ATTEMPTS
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.maxPendingAttempts
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `profile set max_pending_attempts` (#1323, row 3): the retry count of an unapplied local change
 * becomes a settable key, validated with the range the config parser enforces. Every test
 * drives the real command line against a temp config directory with no console; the fixture holds no
 * credential, so the written file is read back as-is.
 */
class ProfileSetPendingAttemptsTest {
    private lateinit var dir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("profile-pending-attempts")
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        dir.toFile().deleteRecursively()
    }

    private val configFile: Path get() = dir.resolve("config.toml")

    private fun writeConfig(text: String) = Files.writeString(configFile, text)

    private val oneProfile =
        """
        [providers.work]
        type = "localfs"
        mode = "mount"
        root_path = "/tmp/work"
        sync_root = "/tmp/work-root"
        """.trimIndent() + "\n"

    /** The cap line as the set command appends it: after the section's last key line. */
    private val withCap = oneProfile.replace("sync_root = \"/tmp/work-root\"\n", "sync_root = \"/tmp/work-root\"\nmax_pending_attempts = ")

    private fun run(vararg args: String): Int {
        out.reset()
        err.reset()
        val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        return code
    }

    private fun config(): String = Files.readString(configFile)

    /** stdout must be exactly one JSON object: anything else on it breaks a front-end's parser. */
    private fun json(): JsonObject {
        val text = out.toString(Charsets.UTF_8).trim()
        assertEquals(1, text.lines().size, "stdout must be a single line of JSON, was: $text")
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun stderr(): String = err.toString(Charsets.UTF_8)

    @Test
    fun `set max_pending_attempts persists the cap, reports the old one and needs a restart`() {
        writeConfig(oneProfile)

        assertEquals(0, run("profile", "set", "work", "max_pending_attempts", "12", "--json"), stderr())
        val r = json()
        assertTrue(r.getValue("ok").jsonPrimitive.boolean)
        assertEquals(12, r.getValue("value").jsonPrimitive.int)
        assertEquals(JsonNull, r.getValue("previous"), "unset before, so no made-up default")
        assertTrue(r.getValue("restart_required").jsonPrimitive.boolean, "the daemon reads it at start")
        assertEquals(withCap + "12\n", config())
        // The engine reads back through the same parser that validates the key (#1323).
        assertEquals(12, SyncConfig.parse(config(), "work").maxPendingAttempts("work"))

        assertEquals(0, run("profile", "set", "work", "max_pending_attempts", "20", "--json"), stderr())
        assertEquals(12, json().getValue("previous").jsonPrimitive.int)

        assertEquals(0, run("profile", "set", "work", "max_pending_attempts", "--unset", "--json"), stderr())
        assertEquals(oneProfile, config())
        assertEquals(8, SyncConfig.parse(config(), "work").maxPendingAttempts("work"), "unset = the default 8")
    }

    // A front-end reads the current value from `profile list --json`: null while unset, the number once set.
    @Test
    fun `profile list json reports max_pending_attempts, null while unset`() {
        writeConfig(oneProfile)
        fun listed() =
            run("profile", "list", "--json").let { code ->
                assertEquals(0, code, stderr())
                json().getValue("profiles").jsonArray.single().jsonObject.getValue("max_pending_attempts")
            }
        assertEquals(JsonNull, listed())
        assertEquals(0, run("profile", "set", "work", "max_pending_attempts", "3", "--json"), stderr())
        assertEquals(3, listed().jsonPrimitive.int)
    }

    @Test
    fun `help explains that the initial attempt counts toward the limit`() {
        assertEquals(0, run("profile", "set", "--help"), stderr())
        val help = out.toString(Charsets.UTF_8).replace(Regex("\\s+"), " ")
        assertTrue("including the first attempt" in help)
        assertTrue("A value of 1 allows zero retries." in help)
    }

    @Test
    fun `set max_pending_attempts takes exactly the range the parser allows, 1 to the ceiling`() {
        writeConfig(oneProfile)

        assertEquals(0, run("profile", "set", "work", "max_pending_attempts", "1", "--json"), stderr())
        assertEquals(1, SyncConfig.parse(config(), "work").maxPendingAttempts("work"))
        assertEquals(0, run("profile", "set", "work", "max_pending_attempts", MAX_PENDING_ATTEMPTS.toString(), "--json"), stderr())
        assertEquals(MAX_PENDING_ATTEMPTS, SyncConfig.parse(config(), "work").maxPendingAttempts("work"))
        assertEquals(withCap + "100\n", config())
    }

    @Test
    fun `set max_pending_attempts refuses anything outside 1 to the ceiling or not a whole number, and changes nothing`() {
        writeConfig(oneProfile)
        val before = config()
        val bound = "must be a whole number from 1 to 100"
        for (bad in listOf("0", "101", "-1", "ten", "", "1.5")) {
            // "--" so a leading minus is a value, not an option.
            assertEquals(1, run("profile", "set", "--json", "work", "max_pending_attempts", "--", bad), "value '$bad'")
            assertEquals("invalid_value", json().getValue("error").jsonPrimitive.content, "value '$bad'")
            assertTrue(bound in json().getValue("message").jsonPrimitive.content, "message for '$bad' must name 1 to 100")
        }
        assertEquals(before, config())
    }
}
