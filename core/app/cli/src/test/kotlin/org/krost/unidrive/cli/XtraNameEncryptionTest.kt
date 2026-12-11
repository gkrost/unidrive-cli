package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.CloudItem
import org.krost.unidrive.sync.SyncConfig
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

/** #1007: name encryption is an opt-in that needs the acknowledged disclaimer, and an engine without it fails closed. */
class XtraNameEncryptionTest {
    private val realListRoot = XtraEnableProbe.listRoot
    private val realAvailable = XtraNameEncryption.available
    private lateinit var dir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err
    private var listings = 0
    private var remote: List<CloudItem> = emptyList()

    private fun config(extra: String = "xtra_encryption = true\nxtra_algorithm = \"aes-gcm-sym\"\n") =
        """
        [general]
        default_profile = "work"

        [providers.work]
        type = "localfs"
        root_path = "/tmp/work"
        """.trimIndent() + "\n" + extra

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("xtra-names")
        Files.writeString(dir.resolve("config.toml"), config())
        listOf("xtra.key", "xtra-sym.key").forEach { Files.writeString(dir.resolve(it), "k") }
        XtraEnableProbe.listRoot = { _, _ ->
            listings++
            remote
        }
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        XtraEnableProbe.listRoot = realListRoot
        XtraNameEncryption.available = realAvailable
        System.setOut(originalOut)
        System.setErr(originalErr)
        dir.toFile().deleteRecursively()
    }

    private fun run(vararg args: String): Int {
        out.reset()
        err.reset()
        val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
        System.out.flush()
        return code
    }

    private fun set(
        key: String,
        value: String,
        vararg extra: String,
    ) = run("profile", "set", "work", key, value, "--json", *extra)

    private fun answer(): JsonObject = Json.parseToJsonElement(out.toString(Charsets.UTF_8).trim()).jsonObject

    private fun error() = answer().getValue("error").jsonPrimitive.content

    private fun configText() = Files.readString(dir.resolve("config.toml"))

    private fun work() = SyncConfig.parseRaw(configText()).providers.getValue("work")

    private val marker get() = dir.resolve("work").resolve(XtraNameEncryption.MARKER_FILE)

    private fun turnOn() = set(XtraNameEncryption.KEY, "true", XtraNameEncryption.ACK_OPTION, "${XtraNameEncryption.DISCLAIMER_VERSION}")

    @Test
    fun `the disclaimer is printed with its version and whether this engine can turn it on`() {
        assertEquals(0, run("xtra", "name-disclaimer", "--json"))
        val a = answer()
        assertEquals(XtraNameEncryption.DISCLAIMER_VERSION, a.getValue("version").jsonPrimitive.int)
        assertFalse(a.getValue("available").jsonPrimitive.boolean)
        assertTrue("cannot be recovered" in a.getValue("text").jsonPrimitive.content)
        assertEquals("--acknowledge-disclaimer 1", a.getValue("acknowledge_option").jsonPrimitive.content)
    }

    @Test
    fun `this engine refuses to turn it on, even acknowledged, and writes nothing`() {
        val before = configText()
        assertEquals(1, turnOn())
        assertEquals("feature_unavailable", error())
        assertEquals(before, configText())
        assertFalse(Files.exists(marker))
    }

    @Test
    fun `turning it on without the acknowledgement or with another version is refused`() {
        XtraNameEncryption.available = true
        assertEquals(1, set(XtraNameEncryption.KEY, "true"))
        assertEquals("acknowledgement_required", error())
        assertEquals(1, set(XtraNameEncryption.KEY, "true", XtraNameEncryption.ACK_OPTION, "0"))
        assertEquals("acknowledgement_required", error())
        assertEquals(null, work().xtra_name_encryption)
        assertEquals(0, listings)
    }

    @Test
    fun `it needs X-tra content encryption with the symmetric key`() {
        XtraNameEncryption.available = true
        Files.writeString(dir.resolve("config.toml"), config(""))
        assertEquals(1, turnOn())
        assertEquals("xtra_encryption_required", error())
        Files.writeString(dir.resolve("config.toml"), config("xtra_encryption = true\nxtra_algorithm = \"aes-gcm\"\n"))
        assertEquals(1, turnOn())
        assertEquals("algorithm_unsupported", error())
    }

    @Test
    fun `an acknowledged turn-on records the version and the marker, after looking at the remote`() {
        XtraNameEncryption.available = true
        assertEquals(0, turnOn(), out.toString(Charsets.UTF_8) + err.toString(Charsets.UTF_8))
        assertEquals(true, work().xtra_name_encryption)
        assertEquals(XtraNameEncryption.DISCLAIMER_VERSION, work().xtra_name_encryption_acknowledged)
        assertTrue(Files.exists(marker))
        assertEquals(1, listings)
    }

    @Test
    fun `a profile with sync state or a non-empty remote cannot turn it on, not even with --force`() {
        XtraNameEncryption.available = true
        remote = listOf(CloudItem("1", "a.txt", "/a.txt", 3, false, null, null, null, null))
        assertEquals(1, set(XtraNameEncryption.KEY, "true", XtraNameEncryption.ACK_OPTION, "1", "--force"))
        assertEquals("remote_not_empty", error())
        assertTrue("--force" !in answer().getValue("message").jsonPrimitive.content)
        Files.createDirectories(dir.resolve("work"))
        Files.write(dir.resolve("work").resolve("state.db"), byteArrayOf(1))
        assertEquals(1, set(XtraNameEncryption.KEY, "true", XtraNameEncryption.ACK_OPTION, "1", "--force"))
        assertEquals("state_present", error())
        assertEquals(null, work().xtra_name_encryption)
    }

    @Test
    fun `while it is on, content encryption cannot go off and the algorithm cannot leave aes-gcm-sym`() {
        XtraNameEncryption.available = true
        assertEquals(0, turnOn())
        assertEquals(1, set(ProfileSettings.XTRA_ENCRYPTION, "false"))
        assertEquals("xtra_name_encryption_on", error())
        assertTrue(
            "turn ${XtraNameEncryption.KEY} off first" in answer().getValue("message").jsonPrimitive.content,
            "the refusal names the switch to turn off, not the key just edited",
        )
        assertEquals(1, set(ProfileSettings.XTRA_ALGORITHM, "aes-gcm"))
        assertEquals("xtra_name_encryption_on", error())
    }

    @Test
    fun `turning it off removes the acknowledgement and the marker`() {
        XtraNameEncryption.available = true
        assertEquals(0, turnOn())
        assertEquals(0, set(XtraNameEncryption.KEY, "false"))
        assertEquals(false, work().xtra_name_encryption)
        assertNull(work().xtra_name_encryption_acknowledged)
        assertFalse(Files.exists(marker))
    }

    // The start refusal for a missing or older acknowledgement (a disclaimer bump) names `profile set <p> KEY true
    // --acknowledge-disclaimer <version>` as its remedy, and a synced profile cannot go off and on again (state_present,
    // remote_not_empty): the on → on edit with the option must re-acknowledge, without a remote listing.
    @Test
    fun `a synced profile refused for a missing acknowledgement re-acknowledges with the remedy the refusal names`() {
        XtraNameEncryption.available = true
        Files.writeString(dir.resolve("config.toml"), config("xtra_encryption = true\nxtra_algorithm = \"aes-gcm-sym\"\nxtra_name_encryption = true\n"))
        Files.createDirectories(dir.resolve("work"))
        Files.write(dir.resolve("work").resolve("state.db"), byteArrayOf(1))
        assertNotNull(XtraNameEncryption.startRefusal("work", work(), dir.resolve("work")), "without the acknowledgement it refuses to start")

        assertEquals(0, turnOn(), out.toString(Charsets.UTF_8) + err.toString(Charsets.UTF_8))

        assertEquals(XtraNameEncryption.DISCLAIMER_VERSION, work().xtra_name_encryption_acknowledged)
        assertNull(XtraNameEncryption.startRefusal("work", work(), dir.resolve("work")), "the remedy the refusal named works")
        assertEquals(0, listings, "a re-acknowledgement turns nothing on: no remote listing")
    }

    @Test
    fun `a re-acknowledgement of another version is refused and keeps what was recorded`() {
        XtraNameEncryption.available = true
        assertEquals(0, turnOn())
        assertEquals(1, set(XtraNameEncryption.KEY, "true", XtraNameEncryption.ACK_OPTION, "0"))
        assertEquals("acknowledgement_required", error())
        assertEquals(XtraNameEncryption.DISCLAIMER_VERSION, work().xtra_name_encryption_acknowledged)
        assertEquals(0, set(XtraNameEncryption.KEY, "true"), "re-setting the switch without the option is no new acknowledgement")
        assertEquals(XtraNameEncryption.DISCLAIMER_VERSION, work().xtra_name_encryption_acknowledged)
    }

    @Test
    fun `the acknowledgement option belongs to turning it on only`() {
        assertEquals(1, set("label", "Work", XtraNameEncryption.ACK_OPTION, "1"))
        assertEquals("invalid_value", error())
    }

    @Test
    fun `the start gate fails closed`() {
        val profileDir = dir.resolve("work")
        val on = work().copy(xtra_name_encryption = true, xtra_name_encryption_acknowledged = 1)
        // This engine has no name encryption: a hand-edited switch refuses.
        assertNotNull(XtraNameEncryption.startRefusal("work", on, profileDir))
        XtraNameEncryption.available = true
        assertNull(XtraNameEncryption.startRefusal("work", on, profileDir))
        assertNotNull(XtraNameEncryption.startRefusal("work", on.copy(xtra_name_encryption_acknowledged = null), profileDir))
        assertNotNull(XtraNameEncryption.startRefusal("work", on.copy(xtra_encryption = false), profileDir))
        // The names key derives from the symmetric master key: a hand-edited algorithm fails closed as the edit would.
        assertNotNull(XtraNameEncryption.startRefusal("work", on.copy(xtra_algorithm = "aes-gcm"), profileDir))
        assertNotNull(XtraNameEncryption.startRefusal("work", on.copy(xtra_algorithm = null), profileDir), "absent is aes-gcm")
        // A profile that remembers the switch but no longer sets it refuses too.
        val off = on.copy(xtra_name_encryption = null, xtra_name_encryption_acknowledged = null)
        assertNull(XtraNameEncryption.startRefusal("work", off, profileDir))
        XtraNamesMarker.follow(XtraNameEncryption.KEY, on, profileDir)
        assertNotNull(XtraNameEncryption.startRefusal("work", off, profileDir))
    }

    @Test
    fun `profile list reports the switch, the accepted version and what this engine offers`() {
        assertEquals(0, run("profile", "list", "--json"))
        val p = answer().getValue("profiles").jsonArray.single().jsonObject
        assertFalse(p.getValue(XtraNameEncryption.KEY).jsonPrimitive.boolean)
        assertEquals("null", p.getValue(XtraNameEncryption.ACK_KEY).toString())
        assertFalse(p.getValue("xtra_name_encryption_available").jsonPrimitive.boolean)
        assertEquals(XtraNameEncryption.DISCLAIMER_VERSION, p.getValue("xtra_name_disclaimer_version").jsonPrimitive.int)
    }
}
