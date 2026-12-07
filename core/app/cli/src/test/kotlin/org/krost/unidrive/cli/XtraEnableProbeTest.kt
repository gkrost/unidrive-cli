package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.NotSignedInException
import org.krost.unidrive.SignInConsole
import org.krost.unidrive.localfs.LocalFsProvider
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #1133: `profile set xtra_encryption true` looks at the remote root when the profile has no sync state. */
class XtraEnableProbeTest {
    private val realCreateProvider = XtraEnableProbe.createProvider
    private val realListRoot = XtraEnableProbe.listRoot
    private lateinit var dir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err
    private var listings = 0

    private val config =
        """
        [general]
        default_profile = "work"

        [providers.work]
        type = "localfs"
        root_path = "/tmp/work"
        """.trimIndent() + "\n"

    private fun item(deleted: Boolean = false) =
        CloudItem("1", "a.txt", "/a.txt", 3, false, null, null, null, null, deleted = deleted)

    private fun fakeRemote(
        items: List<CloudItem>? = null,
        failure: Exception? = null,
    ) {
        XtraEnableProbe.listRoot = { _, _ ->
            listings++
            failure?.let { throw it }
            items.orEmpty()
        }
    }

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("xtra-enable-probe")
        Files.writeString(dir.resolve("config.toml"), config)
        listOf("xtra.key", "xtra-sym.key").forEach { Files.writeString(dir.resolve(it), "k") }
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        XtraEnableProbe.createProvider = realCreateProvider
        XtraEnableProbe.listRoot = realListRoot
        System.setOut(originalOut)
        System.setErr(originalErr)
        dir.toFile().deleteRecursively()
    }

    private fun enable(vararg extra: String): Int {
        out.reset()
        err.reset()
        val code = CommandLine(Main()).execute("-c", dir.toString(), "profile", "set", "work", "xtra_encryption", "true", "--json", *extra)
        System.out.flush()
        return code
    }

    private fun error() = Json.parseToJsonElement(out.toString(Charsets.UTF_8).trim()).jsonObject.getValue("error").jsonPrimitive.content

    private fun configText() = Files.readString(dir.resolve("config.toml"))

    @Test
    fun `an empty remote lets X-tra be turned on`() {
        fakeRemote(emptyList())
        assertEquals(0, enable(), err.toString())
        assertTrue("xtra_encryption = true" in configText())
        assertEquals(1, listings)
    }

    @Test
    fun `a remote that holds only deleted items counts as empty`() {
        fakeRemote(listOf(item(deleted = true)))
        assertEquals(0, enable(), err.toString())
    }

    @Test
    fun `a non-empty remote refuses and writes nothing`() {
        fakeRemote(listOf(item()))
        assertEquals(1, enable())
        assertEquals("remote_not_empty", error())
        assertTrue("wrong size" in out.toString(Charsets.UTF_8))
        assertEquals(config, configText())
    }

    @Test
    fun `a non-empty remote is turned on with --force and is not listed`() {
        fakeRemote(listOf(item()))
        assertEquals(0, enable("--force"), err.toString())
        assertTrue("xtra_encryption = true" in configText())
        assertEquals(0, listings)
    }

    @Test
    fun `a profile with sync state is not listed`() {
        fakeRemote(listOf(item()))
        Files.createDirectories(dir.resolve("work"))
        Files.write(dir.resolve("work").resolve("state.db"), byteArrayOf(1))
        assertEquals(1, enable())
        assertEquals("state_present", error())
        assertEquals(0, listings)
    }

    @Test
    fun `the real probe refuses a signed out provider without starting sign-in`() {
        var signIns = 0
        XtraEnableProbe.createProvider = { _, _ ->
            object : CloudProvider by LocalFsProvider(dir) {
                override suspend fun authenticate(): Unit = throw NotSignedInException("sign in required")

                override suspend fun signIn(console: SignInConsole) {
                    signIns++
                }
            }
        }

        val result = enable()

        assertEquals(0, signIns)
        assertEquals(1, result)
        assertEquals("remote_unlistable", error())
        assertEquals(config, configText())
    }

    @Test
    fun `a listing error refuses and writes nothing`() {
        fakeRemote(failure = IOException("offline"))
        assertEquals(1, enable())
        assertEquals("remote_unlistable", error())
        assertEquals(config, configText())
    }

    @Test
    fun `a listing error is bypassed with --force`() {
        fakeRemote(failure = IOException("offline"))
        assertEquals(0, enable("--force"), err.toString())
        assertTrue("xtra_encryption = true" in configText())
    }

    @Test
    fun `an edit that leaves X-tra on is not probed`() {
        fakeRemote(listOf(item()))
        assertEquals(0, enable("--force"), err.toString())
        listings = 0
        assertEquals(0, enable(), err.toString())
        assertEquals(0, listings)
    }
}
