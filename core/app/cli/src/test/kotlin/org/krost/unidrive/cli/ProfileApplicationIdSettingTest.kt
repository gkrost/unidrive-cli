package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
 * `profile set application_id`: the OneDrive app-registration override at the CLI surface. Every test drives
 * the real command line against a temp config directory, the way a front-end calls it.
 */
class ProfileApplicationIdSettingTest {
    private lateinit var dir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("profile-app-id")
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

    private fun run(vararg args: String): Int {
        out.reset()
        err.reset()
        val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        return code
    }

    private fun stderr(): String = err.toString(Charsets.UTF_8)

    private fun stdout(): String = out.toString(Charsets.UTF_8)

    /** stdout must be exactly one JSON object: anything else on it breaks a front-end's parser. */
    private fun json(): kotlinx.serialization.json.JsonObject {
        val text = stdout().trim()
        assertEquals(1, text.lines().size, "stdout must be a single line of JSON, was: $text")
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun listed(name: String): kotlinx.serialization.json.JsonObject {
        assertEquals(0, run("profile", "list", "--json"))
        return json().getValue("profiles").jsonArray.first { it.jsonObject["name"]!!.jsonPrimitive.content == name }.jsonObject
    }

    private val oneProfile =
        """
        [general]
        default_profile = "work"

        [providers.work]
        type = "localfs"
        mode = "mount"
        label = "Work drive"
        root_path = "/tmp/work"
        sync_root = "/tmp/work-root"
        """.trimIndent() + "\n"

    @Test
    fun `set application_id persists the guid, lists it and needs a restart`() {
        writeConfig(oneProfile)
        val guid = "11111111-2222-3333-4444-555555555555"

        assertEquals(0, run("profile", "set", "work", "application_id", guid, "--json"), stderr())
        val r = json()
        assertEquals(guid, r.getValue("value").jsonPrimitive.content)
        assertEquals(JsonNull, r.getValue("previous"))
        assertTrue(r.getValue("restart_required").jsonPrimitive.boolean, "the daemon reads it at start")
        assertEquals("application_id = \"$guid\"", Regex("application_id = \"[^\"]+\"").find(Files.readString(configFile))?.value)
        assertEquals(guid, listed("work").getValue("application_id").jsonPrimitive.content)

        assertEquals(0, run("profile", "set", "work", "application_id", "--unset", "--json"), stderr())
        assertEquals(oneProfile, Files.readString(configFile))
        assertEquals(JsonNull, listed("work").getValue("application_id"))
    }

    @Test
    fun `set application_id refuses anything that is not a client id guid, and changes nothing`() {
        writeConfig(oneProfile)
        for (bad in listOf(
            "",
            "  ",
            "not-a-guid",
            "12345",
            "11111111-2222-3333-4444-55555555555",
            "11111111222233334444555555555555",
            "zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz",
            "11111111-2222-3333-4444-555555555555-extra",
        )) {
            assertEquals(1, run("profile", "set", "work", "application_id", bad, "--json"), "value '$bad'")
            assertEquals("invalid_value", json().getValue("error").jsonPrimitive.content, "value '$bad'")
        }
        assertEquals(oneProfile, Files.readString(configFile))
    }

    // #1247: include_shared is retired; setting it is refused by name, and the profile is left as it was.
    @Test
    fun `profile set include_shared is refused as retired and changes nothing`() {
        writeConfig(oneProfile)

        for (value in listOf("true", "false")) {
            assertEquals(1, run("profile", "set", "work", "include_shared", value, "--json"), stderr())
            assertEquals("key_retired", json().getValue("error").jsonPrimitive.content, "value '$value'")
        }
        assertEquals(oneProfile, Files.readString(configFile))
    }
}
