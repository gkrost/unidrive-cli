package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.verifyIntegritySetting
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
import kotlin.test.assertTrue

/**
 * `profile set verify_integrity` controls download checks against the provider's recorded hash.
 * Every test drives the real command line
 * against a temp config directory with no console; the fixture holds no credential, so the written
 * file is read back as-is.
 */
class ProfileSetVerifyIntegrityTest {
    private lateinit var dir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("profile-verify-integrity")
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

    /** The key line as the set command appends it: after the section's last key line. */
    private val withKey = oneProfile.replace("sync_root = \"/tmp/work-root\"\n", "sync_root = \"/tmp/work-root\"\nverify_integrity = ")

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
    fun `set verify_integrity persists the value, reports the old one and needs a restart`() {
        writeConfig(oneProfile)

        assertEquals(0, run("profile", "set", "work", "verify_integrity", "true", "--json"), stderr())
        val r = json()
        assertTrue(r.getValue("ok").jsonPrimitive.boolean)
        assertTrue(r.getValue("value").jsonPrimitive.boolean)
        assertEquals(JsonNull, r.getValue("previous"), "unset before, so no made-up default")
        assertTrue(r.getValue("restart_required").jsonPrimitive.boolean, "the daemon reads it at start")
        assertEquals(withKey + "true\n", config())
        // The engine reads back through the same parser that validates the key (#1323).
        assertEquals(true, SyncConfig.parse(config(), "work").verifyIntegritySetting("work"))

        assertEquals(0, run("profile", "set", "work", "verify_integrity", "false", "--json"), stderr())
        assertTrue(json().getValue("previous").jsonPrimitive.boolean)

        assertEquals(0, run("profile", "set", "work", "verify_integrity", "--unset", "--json"), stderr())
        assertEquals(oneProfile, config())
        assertEquals(false, SyncConfig.parse(config(), "work").verifyIntegritySetting("work"), "unset = the [general] default (false here)")
    }

    @Test
    fun `a profile can disable verification and then inherit the enabled general setting again`() {
        writeConfig("[general]\nverify_integrity = true\n\n" + oneProfile + "\n" + oneProfile.replace("work", "other"))

        assertEquals(0, run("profile", "set", "work", "verify_integrity", "false", "--json"), stderr())
        val overridden = SyncConfig.parse(config(), "work")
        assertEquals(false, overridden.verifyIntegritySetting("work"))
        assertEquals(true, overridden.verifyIntegritySetting("other"))

        assertEquals(0, run("profile", "set", "work", "verify_integrity", "--unset", "--json"), stderr())
        val inherited = SyncConfig.parse(config(), "work")
        assertEquals(true, inherited.verifyIntegritySetting("work"))
        assertEquals(true, inherited.verifyIntegritySetting("other"))
    }

    @Test
    fun `set help explains the download check and general default`() {
        assertEquals(0, run("profile", "set", "--help"), stderr())
        val help = out.toString(Charsets.UTF_8).replace(Regex("\\s+"), " ")
        assertTrue("checks downloaded files against the provider's recorded hash when available" in help, help)
        assertTrue("inherits [general].verify_integrity, which defaults to false" in help, help)
    }

    @Test
    fun `set verify_integrity accepts the words true and false in any case`() {
        writeConfig(oneProfile)

        assertEquals(0, run("profile", "set", "work", "verify_integrity", "TRUE", "--json"), stderr())
        assertEquals(withKey + "true\n", config())
        assertEquals(0, run("profile", "set", "work", "verify_integrity", "False", "--json"), stderr())
        assertEquals(withKey + "false\n", config())
    }

    @Test
    fun `set verify_integrity refuses anything that is not true or false, and changes nothing`() {
        writeConfig(oneProfile)
        val before = config()
        for (bad in listOf("yes", "1", "0", "on", "", "wahr")) {
            assertEquals(1, run("profile", "set", "--json", "work", "verify_integrity", bad), "value '$bad'")
            assertEquals("invalid_value", json().getValue("error").jsonPrimitive.content, "value '$bad'")
            assertTrue("must be true or false" in json().getValue("message").jsonPrimitive.content, "message for '$bad'")
        }
        assertEquals(before, config())
    }
}
