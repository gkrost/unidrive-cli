package org.krost.unidrive.cli

import org.krost.unidrive.onedrive.OneDriveProvider
import org.krost.unidrive.sync.ConfigValueException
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * PR #1507 review: a profile value the provider factory refuses (OneDrive `upload_fragment_mb`, the Internxt upload sizes) passes
 * SyncConfig parsing, which only checks the type, and is refused when the provider is built. That refusal is a configuration
 * error and exits 78, which the shipped units list under SuccessExitStatus: an exit 1 would make Restart=on-failure loop on a typo.
 */
class ProviderConfigValueExitTest {
    private lateinit var dir: Path
    private val err = ByteArrayOutputStream()
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("provider-config-value-exit")
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        System.setErr(originalErr)
        dir.toFile().deleteRecursively()
    }

    private fun profile(
        type: String,
        key: String,
        value: Int,
    ) {
        val local = Files.createDirectories(dir.resolve("local"))
        Files.writeString(
            dir.resolve("config.toml"),
            """
            [providers.p]
            type = "$type"
            sync_root = "${local.toString().replace('\\', '/')}"
            $key = $value
            """.trimIndent() + "\n",
        )
    }

    private fun newMain() =
        Main().apply {
            configDir = dir.toString()
            provider = "p"
        }

    private fun runCommand(): Int =
        CommandLine(newMain())
            .also { it.executionExceptionHandler = cliExecutionExceptionHandler }
            .execute("-c", dir.toString(), "-p", "p", "trash", "list", "--remote")

    @Test
    fun `an out-of-range upload_fragment_mb refuses provider creation as a config value`() {
        profile("onedrive", "upload_fragment_mb", 7)
        val e = assertFailsWith<ConfigValueException> { newMain().createProvider() }
        assertTrue("upload_fragment_mb" in e.message.orEmpty(), "the refusal names the key: ${e.message}")
    }

    @Test
    fun `an out-of-range upload_fragment_mb exits 78, not 1`() {
        profile("onedrive", "upload_fragment_mb", 55)
        assertEquals(78, runCommand(), "stderr: $err")
        assertTrue("upload_fragment_mb" in err.toString(Charsets.UTF_8), "stderr names the key: $err")
    }

    @Test
    fun `an internxt upload_chunk_mb below the bridge minimum exits 78, not 1`() {
        profile("internxt", "upload_chunk_mb", 1)
        assertEquals(78, runCommand(), "stderr: $err")
        assertTrue("upload_chunk_mb" in err.toString(Charsets.UTF_8), "stderr names the key: $err")
    }

    @Test
    fun `a valid upload_fragment_mb still builds the provider`() {
        profile("onedrive", "upload_fragment_mb", 10)
        assertIs<OneDriveProvider>(newMain().createProvider())
    }
}
