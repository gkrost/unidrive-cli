package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.MAX_CONCURRENT_TRANSFERS
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.maxConcurrentTransfersOverride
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
 * `profile set max_concurrent_transfers` (#1323, row 1 first half): the daemon's per-profile transfer
 * budget becomes a settable key, validated with the range the config parser enforces. Every test
 * drives the real command line against a temp config directory with no console; the fixture holds no
 * credential, so the written file is read back as-is.
 */
class ProfileSetTransferBudgetTest {
    private lateinit var dir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("profile-transfer-budget")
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

    /** The budget line as the set command appends it: after the section's last key line. */
    private val withBudget = oneProfile.replace("sync_root = \"/tmp/work-root\"\n", "sync_root = \"/tmp/work-root\"\nmax_concurrent_transfers = ")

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
    fun `set max_concurrent_transfers persists the budget, reports the old one and needs a restart`() {
        writeConfig(oneProfile)

        assertEquals(0, run("profile", "set", "work", "max_concurrent_transfers", "8", "--json"), stderr())
        val r = json()
        assertTrue(r.getValue("ok").jsonPrimitive.boolean)
        assertEquals(8, r.getValue("value").jsonPrimitive.int)
        assertEquals(JsonNull, r.getValue("previous"), "unset before, so no made-up default")
        assertTrue(r.getValue("restart_required").jsonPrimitive.boolean, "the daemon reads it at start")
        assertEquals(withBudget + "8\n", config())
        // The engine reads back through the same parser that validates the key (#1323).
        assertEquals(8, SyncConfig.parse(config(), "work").maxConcurrentTransfersOverride("work"))

        assertEquals(0, run("profile", "set", "work", "max_concurrent_transfers", "12", "--json"), stderr())
        assertEquals(8, json().getValue("previous").jsonPrimitive.int)

        assertEquals(0, run("profile", "set", "work", "max_concurrent_transfers", "--unset", "--json"), stderr())
        assertEquals(oneProfile, config())
        assertNull(SyncConfig.parse(config(), "work").maxConcurrentTransfersOverride("work"))
    }

    @Test
    fun `set max_concurrent_transfers takes exactly the range the parser allows, 1 to the ceiling`() {
        writeConfig(oneProfile)

        assertEquals(0, run("profile", "set", "work", "max_concurrent_transfers", "1", "--json"), stderr())
        assertEquals(1, SyncConfig.parse(config(), "work").maxConcurrentTransfersOverride("work"))
        assertEquals(0, run("profile", "set", "work", "max_concurrent_transfers", MAX_CONCURRENT_TRANSFERS.toString(), "--json"), stderr())
        assertEquals(MAX_CONCURRENT_TRANSFERS, SyncConfig.parse(config(), "work").maxConcurrentTransfersOverride("work"))
        assertEquals(withBudget + "$MAX_CONCURRENT_TRANSFERS\n", config())
    }

    @Test
    fun `set max_concurrent_transfers refuses anything outside 1 to the ceiling or not a whole number, and changes nothing`() {
        writeConfig(oneProfile)
        val before = config()
        val bound = "must be a whole number from 1 to $MAX_CONCURRENT_TRANSFERS"
        for (bad in listOf("0", "${MAX_CONCURRENT_TRANSFERS + 1}", "-1", "ten", "", "1.5")) {
            // "--" so a leading minus is a value, not an option.
            assertEquals(1, run("profile", "set", "--json", "work", "max_concurrent_transfers", "--", bad), "value '$bad'")
            assertEquals("invalid_value", json().getValue("error").jsonPrimitive.content, "value '$bad'")
            // Every refusal names the parser's real bound — never a floor of 0, which no valid value has.
            assertTrue(bound in json().getValue("message").jsonPrimitive.content, "message for '$bad' must name 1 to $MAX_CONCURRENT_TRANSFERS")
        }
        assertEquals(before, config())
    }
}
