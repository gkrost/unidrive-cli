package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.AccountName
import org.krost.unidrive.AccountOwner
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

/**
 * #1458: two profiles signed in to one account are named by `doctor` and by the commands that add or sign in one. The
 * account is the stable id a sign-in keeps (account_id), never the display name (docs/dev/specs/cli-account-name.md).
 */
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

    private fun config(
        vararg profiles: Pair<String, String>,
        scopes: Map<String, List<String>> = emptyMap(),
    ) {
        val text =
            profiles.joinToString("\n\n", prefix = "[general]\n\n", postfix = "\n") { (name, type) ->
                "[providers.$name]\ntype = \"$type\"\nmode = \"mount\"" +
                    (scopes[name]?.let { paths -> "\nsync_path = [" + paths.joinToString(", ") { "\"$it\"" } + "]" } ?: "")
            }
        Files.writeString(dir.resolve("config.toml"), text)
    }

    /** A profile signed in to the account [id] (the account_id file a sign-in keeps); null: no id stored. */
    private fun signedIn(
        profile: String,
        id: String?,
    ) {
        Files.createDirectories(dir.resolve(profile))
        AccountOwner.record(dir.resolve(profile), id)
    }

    private fun displayName(
        profile: String,
        name: String,
    ) {
        Files.createDirectories(dir.resolve(profile))
        AccountName.write(dir.resolve(profile), name)
    }

    @Test
    fun `doctor names two profiles of one account and prints no account name`() {
        config("od-a" to "onedrive", "od-b" to "onedrive", "od-c" to "onedrive")
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-pat")
        signedIn("od-c", "id-sam")

        val result = assertNotNull(sharedAccountCheck(dir, "od-a"))

        assertEquals("shared_account", result.check)
        assertEquals(DoctorCommand.Severity.INFO, result.severity, "a legitimate setup: never a WARN, never an exit code")
        assertTrue("od-a" in result.summary && "od-b" in result.summary, result.summary)
        val everything = result.summary + "\n" + result.detail.joinToString("\n")
        assertFalse("od-c" in everything, "a profile alone on its account is not named: $everything")
        assertFalse("id-pat" in everything || "id-sam" in everything, "the account id is personal data: $everything")
    }

    @Test
    fun `doctor says nothing when every account has one profile`() {
        config("od-a" to "onedrive", "od-b" to "onedrive", "ix" to "internxt")
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-sam")
        signedIn("ix", "id-pat")

        for (profile in listOf("od-a", "od-b", "ix")) {
            assertNull(sharedAccountCheck(dir, profile), "the same name under another provider type is another account")
        }
    }

    @Test
    fun `profiles without an account id are skipped`() {
        config("s3a" to "s3", "s3b" to "s3", "od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", null)
        signedIn("od-b", null)

        for (profile in listOf("s3a", "od-a")) assertNull(sharedAccountCheck(dir, profile))
    }

    @Test
    fun `case and surrounding blanks of the id do not make another account`() {
        config("ix1" to "internxt", "ix2" to "internxt")
        signedIn("ix1", "User-Uuid-1")
        signedIn("ix2", "  user-uuid-1 ")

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
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-pat")
        signedIn("od-c", "id-sam")
        signedIn("ix", "id-pat")

        for (profile in listOf("od-c", "ix")) assertNull(sharedAccountCheck(dir, profile), profile)
    }

    @Test
    fun `a profile that is not in the config or has no sign-in gets no check`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-pat")

        assertNull(sharedAccountCheck(dir, "missing"))
        assertNull(sharedAccountCheck(dir, ""))
    }

    @Test
    fun `the shared_account check shows in the doctor json and text with the profiles and no account name`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-pat")
        val checks = listOfNotNull(sharedAccountCheck(dir, "od-a"))

        val json = Json.parseToJsonElement(DoctorCommand().renderJson(checks)).jsonObject
        assertEquals(0, json.getValue("warn_count").jsonPrimitive.content.toInt(), "INFO counts as no warning")
        assertEquals(0, json.getValue("err_count").jsonPrimitive.content.toInt())
        val entry = json.getValue("checks").jsonArray.single().jsonObject
        assertEquals("shared_account", entry.getValue("check").jsonPrimitive.content)
        assertEquals("info", entry.getValue("severity").jsonPrimitive.content)
        assertTrue("od-a" in entry.getValue("summary").jsonPrimitive.content)
        val text = DoctorCommand().renderText("od-a", checks, detail = true)
        assertTrue("[INFO] shared_account:" in text, text)
        assertTrue("0 warning(s), 0 error(s)" in text, text)
        assertEquals(0, checks.maxOf { it.severity.rank }, "doctor's exit code is the worst rank: 0")
        assertFalse("id-pat" in text + json.toString(), "the account id never reaches the report")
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
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-pat")

        val note = assertNotNull(sharedAccountNote(dir, "od-b"))

        assertTrue("od-a" in note && "od-b" in note, note)
        assertFalse("id-pat" in note, note)
        assertNull(sharedAccountNote(dir, "missing"))
    }

    @Test
    fun `the note is null for a profile alone on its account`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-sam")

        assertNull(sharedAccountNote(dir, "od-b"))
    }

    // Review P2: a display name is not an account. Two accounts of one person usually share it.
    @Test
    fun `the same display name on two account ids is two accounts and says nothing`() {
        config("personal" to "onedrive", "work" to "onedrive")
        signedIn("personal", "id-1")
        signedIn("work", "id-2")
        displayName("personal", "Pat Example")
        displayName("work", "Pat Example")

        assertNull(sharedAccountCheck(dir, "personal"))
        assertNull(sharedAccountNote(dir, "work"))
    }

    @Test
    fun `one account id under two display names is one account`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "id-1")
        signedIn("od-b", "id-1")
        displayName("od-a", "Pat Example")
        displayName("od-b", "Pat Renamed")

        val summary = assertNotNull(sharedAccountCheck(dir, "od-a")).summary
        assertTrue("od-a" in summary && "od-b" in summary, summary)
    }

    // An Internxt profile signed in through the interactive `auth` keeps an id and no name: it is still seen.
    @Test
    fun `a profile with an id and no display name is grouped`() {
        config("ix1" to "internxt", "ix2" to "internxt")
        signedIn("ix1", "uuid-1")
        signedIn("ix2", "uuid-1")
        displayName("ix1", "me@example.test")

        assertTrue("ix2" in assertNotNull(sharedAccountCheck(dir, "ix1")).summary)
        assertTrue("'ix1'" in assertNotNull(sharedAccountNote(dir, "ix2")))
    }

    @Test
    fun `the detail line says the account id outlives a sign-out`() {
        config("od-a" to "onedrive", "od-b" to "onedrive")
        signedIn("od-a", "id-1")
        signedIn("od-b", "id-1")

        val detail = assertNotNull(sharedAccountCheck(dir, "od-a")).detail.joinToString("\n")
        assertTrue("sign-out keeps it" in detail, detail)
    }

    // Review enhancement: two profiles of one account over disjoint folders never write into each other's.
    @Test
    fun `disjoint sync_path scopes soften the detail line and keep the check`() {
        config("docs" to "onedrive", "photos" to "onedrive", scopes = mapOf("docs" to listOf("/Documents"), "photos" to listOf("/Pictures")))
        signedIn("docs", "id-1")
        signedIn("photos", "id-1")

        val detail = assertNotNull(sharedAccountCheck(dir, "docs")).detail.joinToString("\n")
        assertTrue("do not overlap" in detail, detail)
        assertFalse("remote change for the other" in detail, detail)
    }

    @Test
    fun `nested, case-different or whole-drive scopes overlap`() {
        for (scopes in listOf(
            mapOf("a" to listOf("/Documents"), "b" to listOf("/Documents/Work")),
            mapOf("a" to listOf("/Documents"), "b" to listOf("/documents")),
            mapOf("a" to listOf("/Documents")),
        )) {
            config("a" to "onedrive", "b" to "onedrive", scopes = scopes)
            signedIn("a", "id-1")
            signedIn("b", "id-1")

            val detail = assertNotNull(sharedAccountCheck(dir, "a")).detail.joinToString("\n")
            assertTrue("remote change for the other" in detail, "$scopes: $detail")
        }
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
    fun `profile add --json carries the warning and still adds when the kept profile folder holds an account another profile uses`() {
        config("od-a" to "onedrive")
        signedIn("od-a", "id-pat")
        signedIn("od-b", "ID-PAT")

        val code = run("profile", "add", "--type", "onedrive", "--name", "od-b", "--mode", "mount", "--json")

        assertEquals(0, code, err.toString(Charsets.UTF_8) + out.toString(Charsets.UTF_8))
        assertTrue("od-b" in Files.readString(dir.resolve("config.toml")), "the profile is added, not refused")
        assertEquals(1, out.toString(Charsets.UTF_8).trim().lines().size, "stdout stays one JSON line")
        val reply = Json.parseToJsonElement(out.toString(Charsets.UTF_8)).jsonObject
        assertEquals(true, reply.getValue("ok").jsonPrimitive.content.toBoolean())
        val note = reply.getValue("warnings").jsonArray.single { "same account" in it.jsonPrimitive.content }.jsonPrimitive.content
        assertTrue("profile 'od-b'" in note && "'od-a'" in note, note)
        assertFalse("id-pat" in note.lowercase(), "the account id is not printed: $note")
        assertFalse("same account" in err.toString(Charsets.UTF_8), "with --json the note travels in the reply, not on stderr")
    }

    @Test
    fun `profile add without --json prints the note on stderr`() {
        config("od-a" to "onedrive")
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-pat")

        assertEquals(0, run("profile", "add", "--type", "onedrive", "--name", "od-b", "--mode", "mount"), err.toString(Charsets.UTF_8))
        val note = err.toString(Charsets.UTF_8)
        assertTrue("Note: profile 'od-b' is signed in to the same account as 'od-a'" in note, note)
    }

    @Test
    fun `profile add says nothing when no other profile uses the kept account`() {
        config("od-a" to "onedrive")
        signedIn("od-a", "id-pat")
        signedIn("od-b", "id-sam")

        assertEquals(0, run("profile", "add", "--type", "onedrive", "--name", "od-b", "--mode", "mount", "--json"), err.toString(Charsets.UTF_8))
        assertEquals("", err.toString(Charsets.UTF_8))
    }

    @Test
    fun `profile add of a profile with no sign-in says nothing`() {
        config("od-a" to "onedrive")
        signedIn("od-a", "id-pat")

        assertEquals(0, run("profile", "add", "--type", "onedrive", "--name", "od-b", "--mode", "mount", "--json"), err.toString(Charsets.UTF_8))
        assertEquals("", err.toString(Charsets.UTF_8))
    }
}
