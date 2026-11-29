package org.krost.unidrive.cli

import org.krost.unidrive.io.XTRA_PASSPHRASE_ENV
import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.testing.TestScratch
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import picocli.CommandLine
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * #1041: a profile that ran encrypted remembers it ([XtraEncryptionMarker]); a config.toml that later says off by a hand
 * edit refuses the daemon start, the mount start and the CLI sync, and only `profile set ... xtra_encryption false` turns
 * it off (and clears the marker). A profile that never encrypted is not affected.
 */
class XtraEncryptionMarkerTest {
    private val pass = "marker-pass-1234"
    private val base: Path = TestScratch.directory("xtra-marker")
    private val profileDir: Path = base.resolve("work")
    private val syncRoot: Path = Files.createDirectories(base.resolve("sync-root"))
    private val remote: Path = Files.createDirectories(base.resolve("remote"))

    @AfterTest
    fun tearDown() {
        base.toFile().deleteRecursively()
    }

    private fun writeConfig(
        mode: String,
        encryption: String?,
    ) {
        Files.writeString(
            base.resolve("config.toml"),
            listOfNotNull(
                "[providers.work]",
                "type = \"localfs\"",
                "mode = \"$mode\"",
                "sync_root = \"${syncRoot.toString().replace('\\', '/')}\"",
                "root_path = \"${remote.toString().replace('\\', '/')}\"",
                encryption?.let { "xtra_encryption = $it" },
                encryption?.let { "xtra_algorithm = \"aes-gcm-sym\"" },
            ).joinToString("\n", postfix = "\n"),
        )
    }

    private fun newMain(): Main =
        Main().apply {
            nonInteractive = true
            passphraseSourcesFactory = { PassphraseSources(env = { if (it == XTRA_PASSPHRASE_ENV) pass else null }, consolePresent = { false }) }
        }

    /**
     * Runs [args] in-process on a thread of its own and returns the [LifecycleError] it refused with; null when it ended
     * without one or is still running after the limit (a daemon that started instead of refusing).
     */
    private fun refusalOf(vararg args: String): LifecycleError? {
        val refusal = AtomicReference<LifecycleError?>()
        val run =
            Thread {
                val cli = CommandLine(newMain())
                cli.executionExceptionHandler =
                    CommandLine.IExecutionExceptionHandler { ex, _, _ ->
                        refusal.set(ex as? LifecycleError)
                        1
                    }
                cli.execute("-c", base.toString(), "-p", "work", *args)
            }.apply { isDaemon = true }
        run.start()
        run.join(30_000)
        return refusal.get()
    }

    private fun profileSet(vararg args: String): Int = CommandLine(newMain()).execute("-c", base.toString(), "profile", "set", "work", *args)

    private fun rawWork() = SyncConfig.parseRaw(Files.readString(base.resolve("config.toml"))).providers.getValue("work")

    private fun hasSyncState() = Files.writeString(Files.createDirectories(profileDir).resolve("state.db"), "x")

    @Test
    fun `a hand-edited off with the marker refuses the provider the CLI sync builds`() {
        // `sync` builds its provider with Main.createProvider before it scans; it ends with System.exit, so the
        // refusal is asserted on that call rather than on a whole in-process run.
        writeConfig("mirror", encryption = null)
        XtraEncryptionMarker.set(profileDir)
        val main = newMain().also { CommandLine(it).parseArgs("-c", base.toString(), "-p", "work", "sync") }

        val refusal = assertFailsWith<LifecycleError> { main.createProvider() }

        assertEquals("xtra_encryption_dropped", refusal.token)
        assertTrue(refusal.message!!.contains("unidrive profile set work xtra_encryption false"), refusal.message)
    }

    @Test
    fun `a hand-edited off with the marker refuses the daemon start`() {
        writeConfig("mirror", encryption = "false")
        XtraEncryptionMarker.set(profileDir)

        val refusal = assertNotNull(refusalOf("daemon", "run"), "the daemon start must refuse")

        assertEquals("xtra_encryption_dropped", refusal.token)
        assertEquals(Main().MODE_REFUSAL_EXIT, refusal.exitCode, "a config refusal the service unit does not restart")
    }

    @Test
    fun `a hand-edited off with the marker refuses the mount start`() {
        writeConfig("mount", encryption = null)
        XtraEncryptionMarker.set(profileDir)

        assertEquals("xtra_encryption_dropped", assertNotNull(refusalOf("mount", Files.createDirectories(base.resolve("mnt")).toString())).token)
    }

    @Test
    fun `a deliberate off with profile set clears the marker and the profile runs`() {
        XtraSymmetricKeyStore(base.resolve("xtra-sym.key")).generate(pass.toCharArray())
        writeConfig("mirror", encryption = "true")
        XtraEncryptionMarker.set(profileDir)
        hasSyncState()

        assertEquals(0, profileSet("xtra_encryption", "false", "--force"))

        assertFalse(XtraEncryptionMarker.isSet(profileDir), "the deliberate off clears the marker")
        val provider = FakeCloudProvider()
        assertSame(provider, newMain().wrapWithXtra(rawWork(), provider, profileDir), "the profile runs, unwrapped")
    }

    @Test
    fun `profile set --unset clears the marker`() {
        writeConfig("mirror", encryption = "true")
        XtraEncryptionMarker.set(profileDir)

        assertEquals(0, profileSet("xtra_encryption", "--unset"))

        assertFalse(XtraEncryptionMarker.isSet(profileDir), "--unset is a deliberate off, like false")
    }

    @Test
    fun `a marker that cannot be written refuses in one line`() {
        // A regular file where the profile folder belongs: the marker's folder cannot be created on any OS (a
        // directory at the marker's own path would count as a marker already there).
        XtraSymmetricKeyStore(base.resolve("xtra-sym.key")).generate(pass.toCharArray())
        writeConfig("mirror", encryption = "true")
        Files.writeString(profileDir, "not a folder")

        val refusal = assertFailsWith<LifecycleError> { newMain().wrapWithXtra(rawWork(), FakeCloudProvider(), profileDir) }

        assertEquals("xtra_marker_write_failed", refusal.token)
        assertFalse(refusal.message!!.contains('\n'), refusal.message)
    }

    @Test
    fun `the command the refusal names turns a hand-edited off into a deliberate one`() {
        writeConfig("mirror", encryption = null)
        XtraEncryptionMarker.set(profileDir)
        hasSyncState()

        assertEquals(0, profileSet("xtra_encryption", "false"), "no --force: the effective value does not change")

        assertFalse(XtraEncryptionMarker.isSet(profileDir))
        assertEquals(null, XtraEncryptionMarker.droppedLine("work", rawWork(), profileDir), "the daemon and mount gates pass")
    }

    @Test
    fun `a never-encrypted profile runs and gets no marker`() {
        writeConfig("mirror", encryption = null)
        val provider = FakeCloudProvider()

        assertSame(provider, newMain().wrapWithXtra(rawWork(), provider, profileDir))
        assertEquals(null, XtraEncryptionMarker.droppedLine("work", rawWork(), profileDir))
        assertFalse(XtraEncryptionMarker.isSet(profileDir))
    }

    @Test
    fun `an encrypted profile gets the marker on its first start`() {
        XtraSymmetricKeyStore(base.resolve("xtra-sym.key")).generate(pass.toCharArray())
        writeConfig("mirror", encryption = "true")

        newMain().wrapWithXtra(rawWork(), FakeCloudProvider(), profileDir)

        assertTrue(XtraEncryptionMarker.isSet(profileDir))
    }

    @Test
    fun `turning encryption on with profile set sets the marker`() {
        XtraSymmetricKeyStore(base.resolve("xtra-sym.key")).generate(pass.toCharArray())
        writeConfig("mirror", encryption = null)

        assertEquals(0, profileSet("xtra_encryption", "true"))

        assertTrue(XtraEncryptionMarker.isSet(profileDir))
    }
}
