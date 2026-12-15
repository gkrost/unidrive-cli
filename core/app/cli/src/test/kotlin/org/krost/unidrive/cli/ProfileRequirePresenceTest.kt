package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.PresencePolicy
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * #1553: `[providers.<name>] require_presence` overrides `[general] require_presence` for one profile, weaker values
 * included (owner decision 2026-12-15). `profile set` writes and unsets it, `profile list --json` reports the profile's
 * own value and the effective one, and the CLI's guard ([CliPresence.policyOf]) resolves it as `daemon run` does.
 */
class ProfileRequirePresenceTest {
    private lateinit var dir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("profile-require-presence")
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

    private fun profile(name: String) =
        """
        [providers.$name]
        type = "localfs"
        mode = "mount"
        root_path = "/tmp/$name"
        sync_root = "/tmp/$name-root"
        """.trimIndent() + "\n"

    private val twoProfiles = "[general]\nrequire_presence = \"destructive\"\n\n" + profile("work") + "\n" + profile("home")

    private fun run(vararg args: String): Int {
        out.reset()
        err.reset()
        val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        return code
    }

    private fun config(): String = Files.readString(configFile)

    private fun json(): JsonObject = Json.parseToJsonElement(out.toString(Charsets.UTF_8).trim()).jsonObject

    private fun stderr(): String = err.toString(Charsets.UTF_8)

    private fun listed(name: String): JsonObject {
        assertEquals(0, run("profile", "list", "--json"), stderr())
        return json().getValue("profiles").jsonArray.map { it.jsonObject }.first { it.getValue("name").jsonPrimitive.content == name }
    }

    @Test
    fun `set require_presence off on one profile writes it there and leaves the other profile on general`() {
        Files.writeString(configFile, twoProfiles)

        assertEquals(0, run("profile", "set", "work", "require_presence", "off", "--json"), stderr())
        val r = json()
        assertTrue(r.getValue("ok").jsonPrimitive.boolean)
        assertEquals("off", r.getValue("value").jsonPrimitive.content)
        assertEquals(JsonNull, r.getValue("previous"))
        assertTrue(r.getValue("restart_required").jsonPrimitive.boolean, "the daemon reads it at start")
        assertTrue("[providers.work]\ntype = \"localfs\"\nmode = \"mount\"\nroot_path = \"/tmp/work\"\nsync_root = \"/tmp/work-root\"\nrequire_presence = \"off\"\n" in config(), config())

        assertEquals(PresencePolicy.OFF, CliPresence.policyOf(dir) { "work" })
        assertEquals(PresencePolicy.DESTRUCTIVE, CliPresence.policyOf(dir) { "home" })
    }

    @Test
    fun `unset require_presence removes the key so the profile inherits general again`() {
        Files.writeString(configFile, twoProfiles)
        assertEquals(0, run("profile", "set", "work", "require_presence", "admin", "--json"), stderr())
        assertEquals(PresencePolicy.ADMIN, CliPresence.policyOf(dir) { "work" })

        assertEquals(0, run("profile", "set", "work", "require_presence", "--unset", "--json"), stderr())
        assertEquals("admin", json().getValue("previous").jsonPrimitive.content)
        assertEquals(twoProfiles, config())
        assertEquals(PresencePolicy.DESTRUCTIVE, CliPresence.policyOf(dir) { "work" })
    }

    @Test
    fun `set require_presence refuses a value outside the three and changes nothing`() {
        Files.writeString(configFile, twoProfiles)
        for (bad in listOf("on", "destructve", "", "true")) {
            assertEquals(1, run("profile", "set", "--json", "work", "require_presence", bad), "value '$bad'")
            assertEquals("invalid_value", json().getValue("error").jsonPrimitive.content, "value '$bad'")
        }
        assertEquals(twoProfiles, config())
    }

    @Test
    fun `profile list reports the profile's own require_presence and the effective one`() {
        Files.writeString(configFile, twoProfiles)
        assertEquals(0, run("profile", "set", "work", "require_presence", "off", "--json"), stderr())

        val work = listed("work")
        assertEquals("off", work.getValue("require_presence").jsonPrimitive.content)
        assertEquals("off", work.getValue("require_presence_effective").jsonPrimitive.content)
        val home = listed("home")
        assertEquals(JsonNull, home.getValue("require_presence"), "no own value: null, never a made-up one")
        assertEquals("destructive", home.getValue("require_presence_effective").jsonPrimitive.content)
    }

    @Test
    fun `profile list reports off as effective when neither general nor the profile sets it`() {
        Files.writeString(configFile, profile("work"))
        val work = listed("work")
        assertEquals(JsonNull, work.getValue("require_presence"))
        assertEquals("off", work.getValue("require_presence_effective").jsonPrimitive.content)
    }

    @Test
    fun `the CLI guard refuses a typo in the profile's require_presence as config_invalid, never as off`() {
        Files.writeString(configFile, twoProfiles.replace("sync_root = \"/tmp/work-root\"\n", "sync_root = \"/tmp/work-root\"\nrequire_presence = \"of\"\n"))
        val e = assertFailsWith<LifecycleError> { CliPresence.policyOf(dir) { "work" } }
        assertEquals("config_invalid", e.token)
    }

    @Test
    fun `the CLI guard does not resolve the profile when no profile sets require_presence`() {
        Files.writeString(configFile, twoProfiles)
        assertEquals(PresencePolicy.DESTRUCTIVE, CliPresence.policyOf(dir) { fail("the profile was resolved although no profile overrides general") })
    }
}
