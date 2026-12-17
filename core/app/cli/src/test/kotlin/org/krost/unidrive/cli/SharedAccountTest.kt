package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.AccountName
import org.krost.unidrive.ProviderRegistry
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** #1458: two profiles signed in to one account are named by `doctor` and by the commands that add or sign in one. */
class SharedAccountTest {
    private lateinit var dir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("shared-account")
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        LifecycleHooks.factoryFor = { ProviderRegistry.get(it) }
        dir.toFile().deleteRecursively()
    }

    private fun config(vararg profiles: Pair<String, String>) {
        val text =
            profiles.joinToString("\n\n", prefix = "[general]\n\n", postfix = "\n") { (name, type) ->
                "[providers.$name]\ntype = \"$type\"\nmode = \"mount\""
            }
        Files.writeString(dir.resolve("config.toml"), text)
    }

    private fun signedIn(
        profile: String,
        account: String?,
    ) {
        Files.createDirectories(dir.resolve(profile))
        AccountName.write(dir.resolve(profile), account)
    }

    @Test
    fun `doctor names two profiles of one account and prints no account name`() {
        config("od-a" to "onedrive", "od-b" to "onedrive", "od-c" to "onedrive")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "Pat Example")
        signedIn("od-c", "Sam Other")

        val result = assertNotNull(sharedAccountCheck(dir, "od-a"))

        assertEquals("shared_account", result.check)
        assertEquals(DoctorCommand.Severity.WARN, result.severity)
        assertTrue("od-a" in result.summary && "od-b" in result.summary, result.summary)
        val everything = result.summary + "\n" + result.detail.joinToString("\n")
        assertFalse("od-c" in everything, "a profile alone on its account is not named: $everything")
        assertFalse("Pat" in everything || "Sam" in everything, "the account name is personal data: $everything")
    }

    @Test
    fun `doctor says nothing when every account has one profile`() {
        config("od-a" to "onedrive", "od-b" to "onedrive", "ix" to "internxt")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "Sam Other")
        signedIn("ix", "Pat Example")

        for (profile in listOf("od-a", "od-b", "ix")) {
            assertNull(sharedAccountCheck(dir, profile), "the same name under another provider type is another account")
        }
    }

    @Test
    fun `profiles without an account name are skipped`() {
        config("s3a" to "s3", "s3b" to "s3", "od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", null)
        signedIn("od-b", null)

        for (profile in listOf("s3a", "od-a")) assertNull(sharedAccountCheck(dir, profile))
    }

    @Test
    fun `case and surrounding blanks do not make another account`() {
        config("ix1" to "internxt", "ix2" to "internxt")
        signedIn("ix1", "Me@Example.test")
        signedIn("ix2", "  me@example.test ")

        assertTrue("ix1" in assertNotNull(sharedAccountCheck(dir, "ix2")).summary)
    }

    @Test
    fun `only the checked profile's own account is named when two accounts are each shared`() {
        config("a1" to "onedrive", "a2" to "onedrive", "b1" to "internxt", "b2" to "internxt")
        signedIn("a1", "x")
        signedIn("a2", "x")
        signedIn("b1", "y")
        signedIn("b2", "y")

        val summary = assertNotNull(sharedAccountCheck(dir, "a1")).summary
        assertTrue("a1" in summary && "a2" in summary, summary)
        assertFalse("b1" in summary || "b2" in summary, "the other pair is not this profile's business: $summary")
    }

    @Test
    fun `a pair of profiles elsewhere in the config is silent for a profile that is not in it`() {
        config("od-a" to "onedrive", "od-b" to "onedrive", "od-c" to "onedrive", "ix" to "internxt")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "Pat Example")
        signedIn("od-c", "Sam Other")
        signedIn("ix", "Pat Example")

        for (profile in listOf("od-c", "ix")) assertNull(sharedAccountCheck(dir, profile), profile)
    }

    @Test
    fun `a profile that is not in the config or has no sign-in gets no check`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "Pat Example")

        assertNull(sharedAccountCheck(dir, "missing"))
        assertNull(sharedAccountCheck(dir, ""))
    }

    @Test
    fun `the shared_account check shows in the doctor json and text with the profiles and no account name`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "Pat Example")
        val checks = listOfNotNull(sharedAccountCheck(dir, "od-a"))

        val json = Json.parseToJsonElement(DoctorCommand().renderJson(checks)).jsonObject
        assertEquals(1, json.getValue("warn_count").jsonPrimitive.content.toInt())
        val entry = json.getValue("checks").jsonArray.single().jsonObject
        assertEquals("shared_account", entry.getValue("check").jsonPrimitive.content)
        assertEquals("warn", entry.getValue("severity").jsonPrimitive.content)
        assertTrue("od-a" in entry.getValue("summary").jsonPrimitive.content)
        val text = DoctorCommand().renderText("od-a", checks, detail = true)
        assertTrue("[WARN] shared_account:" in text, text)
        assertFalse("Pat" in text + json.toString(), "the account name never reaches the report")
    }

    @Test
    fun `a missing or wedged config gives no shared_account check instead of failing doctor`() {
        assertNull(sharedAccountCheck(dir, "od-a"))
        Files.writeString(dir.resolve("config.toml"), "this is = = not toml [[[")
        assertNull(sharedAccountCheck(dir, "od-a"))
    }

    @Test
    fun `the note names the other profile and never the account`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "Pat Example")

        val note = assertNotNull(sharedAccountNote(dir, "od-b"))

        assertTrue("od-a" in note && "od-b" in note, note)
        assertFalse("Pat" in note, note)
        assertNull(sharedAccountNote(dir, "missing"))
    }

    @Test
    fun `the note is null for a profile alone on its account`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "Sam Other")

        assertNull(sharedAccountNote(dir, "od-b"))
    }

    private fun run(vararg args: String): Int {
        out.reset()
        err.reset()
        val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        return code
    }

    // profile add warns and does not refuse: the account is known at add time only from a folder an earlier profile of
    // that name left behind with its sign-in (`profile remove --keep-data`); otherwise it is known at the sign-in.
    @Test
    fun `profile add warns and still adds when the kept profile folder holds an account another profile uses`() {
        config("od-a" to "onedrive")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "pat example")

        val code = run("profile", "add", "--type", "onedrive", "--name", "od-b", "--mode", "mount", "--json")

        assertEquals(0, code, err.toString(Charsets.UTF_8) + out.toString(Charsets.UTF_8))
        assertTrue("od-b" in Files.readString(dir.resolve("config.toml")), "the profile is added, not refused")
        val note = err.toString(Charsets.UTF_8)
        assertTrue("od-a" in note && "od-b" in note, note)
        assertFalse("Pat" in note || "pat" in note, "the account name is not printed: $note")
        assertEquals(1, out.toString(Charsets.UTF_8).trim().lines().size, "stdout stays one JSON line")
        assertEquals(true, Json.parseToJsonElement(out.toString(Charsets.UTF_8)).jsonObject.getValue("ok").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `profile add says nothing when no other profile uses the kept account`() {
        config("od-a" to "onedrive")
        signedIn("od-a", "Pat Example")
        signedIn("od-b", "Sam Other")

        assertEquals(0, run("profile", "add", "--type", "onedrive", "--name", "od-b", "--mode", "mount", "--json"), err.toString(Charsets.UTF_8))
        assertEquals("", err.toString(Charsets.UTF_8))
    }

    @Test
    fun `profile add of a profile with no sign-in says nothing`() {
        config("od-a" to "onedrive")
        signedIn("od-a", "Pat Example")

        assertEquals(0, run("profile", "add", "--type", "onedrive", "--name", "od-b", "--mode", "mount", "--json"), err.toString(Charsets.UTF_8))
        assertEquals("", err.toString(Charsets.UTF_8))
    }
}
