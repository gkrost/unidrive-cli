package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.ProviderException
import org.krost.unidrive.RemoteNotAFolderException
import org.krost.unidrive.cli.LsCommand.Companion.DaemonLsView
import org.krost.unidrive.cli.LsCommand.Companion.ViewEntryParsed
import org.krost.unidrive.localfs.LocalFsProvider
import org.krost.unidrive.onedrive.GraphApiException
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** #825: `ls` says when it serves the daemon view, and `ls --live` words a missing path as its own. */
class LsGroundTruthTest {
    private lateinit var dir: Path
    private val originalOut = System.out
    private val originalErr = System.err
    private lateinit var out: ByteArrayOutputStream
    private lateinit var err: ByteArrayOutputStream

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("ls-ground-truth")
        out = ByteArrayOutputStream()
        err = ByteArrayOutputStream()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
    }

    /** Answers a folder walk through a missing or non-folder segment the way Internxt does. */
    private class InternxtShapedProvider(
        private val inner: LocalFsProvider,
        private val root: Path,
    ) : CloudProvider by inner {
        override suspend fun listChildren(path: String): List<CloudItem> {
            if (path != "/" && !Files.isDirectory(root.resolve(path.removePrefix("/")))) {
                val seg = path.substringAfterLast('/')
                throw ProviderException("Folder not found: $seg in $path")
            }
            return inner.listChildren(path)
        }

        override suspend fun getMetadata(path: String): CloudItem {
            if (!Files.exists(root.resolve(path.removePrefix("/")))) throw ProviderException("Item not found: $path")
            return inner.getMetadata(path)
        }
    }

    private fun internxtShaped() = InternxtShapedProvider(LocalFsProvider(dir), dir)

    @Test
    fun `a missing path under live gives no such remote path, not the provider error`() =
        runBlocking {
            assertNull(LsCommand.listLive(internxtShaped(), "/Nope"))
        }

    @Test
    fun `a file the folder walk refuses still lists under live`() =
        runBlocking {
            Files.writeString(dir.resolve("a.txt"), "hi")
            assertEquals(listOf("a.txt"), LsCommand.listLive(internxtShaped(), "/a.txt")?.map { it.name })
        }

    @Test
    fun `a listing failure that is not a not-found still propagates`() {
        val failing =
            object : CloudProvider by LocalFsProvider(dir) {
                override suspend fun listChildren(path: String): List<CloudItem> = throw ProviderException("HTTP 503", httpStatus = 503)
            }
        assertFailsWith<ProviderException> { runBlocking { LsCommand.listLive(failing, "/x") } }
    }

    /**
     * #1453: Graph answers the children URL of an item that is not a folder with HTTP 422 and the error code
     * `notSupported`, not with a not-found. The OneDrive service folds the body into the message and keeps the code
     * nowhere else; [status] and [code] vary per test.
     */
    private fun graphRefusal(
        status: Int,
        code: String = "notSupported",
    ): GraphApiException =
        GraphApiException(
            """API error: $status - {"error":{"code":"$code",""" +
                """"message":"Children cannot be listed from an item that is not a folder. To get details on an item use the GET method on the item itself","innerError":{}}}""",
            status,
        )

    /** The refusal as OneDriveProvider.listChildren hands it over: typed, with Graph's answer as the cause. */
    private fun notAFolder(): RemoteNotAFolderException =
        RemoteNotAFolderException("Not a folder on OneDrive: /a.txt (HTTP 422 notSupported)", graphRefusal(422), httpStatus = 422)

    /** Answers every children request with [refusal]; the metadata probe reads the real directory. */
    private fun oneDriveShaped(refusal: Exception): CloudProvider =
        object : CloudProvider by LocalFsProvider(dir) {
            override suspend fun listChildren(path: String): List<CloudItem> = throw refusal
        }

    @Test
    fun `a file path the provider refuses as not a folder still lists under live`() =
        runBlocking {
            Files.writeString(dir.resolve("a.txt"), "hi")
            assertEquals(listOf("a.txt"), LsCommand.listLive(oneDriveShaped(notAFolder()), "/a.txt")?.map { it.name })
        }

    @Test
    fun `a 422 that is not the not-a-folder refusal still propagates`() {
        val provider = oneDriveShaped(graphRefusal(422, code = "invalidRequest"))
        assertFailsWith<GraphApiException> { runBlocking { LsCommand.listLive(provider, "/a.txt") } }
    }

    @Test
    fun `a notSupported answer that is not a 422 still propagates`() {
        val provider = oneDriveShaped(graphRefusal(400))
        assertFailsWith<GraphApiException> { runBlocking { LsCommand.listLive(provider, "/a.txt") } }
    }

    // The refusal is only the fall-through: the probe decides, and its own failure is what the caller gets.
    @Test
    fun `a refused path whose metadata probe fails propagates the probe's error, not the refusal`() {
        val probeFailure = ProviderException("API error: 503 Service Unavailable", httpStatus = 503)
        val provider =
            object : CloudProvider by LocalFsProvider(dir) {
                override suspend fun listChildren(path: String): List<CloudItem> = throw notAFolder()

                override suspend fun getMetadata(path: String): CloudItem = throw probeFailure
            }
        val thrown = assertFailsWith<ProviderException> { runBlocking { LsCommand.listLive(provider, "/a.txt") } }
        assertSame(probeFailure, thrown)
    }

    // The refusal is a fall-through only for what the probe proves a file: a path whose metadata says folder, refused as
    // not a folder, is the provider contradicting itself, and listing it as empty would hide that behind exit 0.
    @Test
    fun `a folder the provider refuses as not a folder fails with the refusal, never an empty listing`() {
        Files.createDirectories(dir.resolve("sub"))
        val refusal = notAFolder()
        val thrown = assertFailsWith<RemoteNotAFolderException> { runBlocking { LsCommand.listLive(oneDriveShaped(refusal), "/sub") } }
        assertSame(refusal, thrown)
    }

    // The command of the issue, `unidrive ls --live /folder/file.bin`, with the provider the CLI is given answering
    // like OneDrive; the metadata probe reads the real directory.
    @Test
    fun `ls --live on a file path exits 0 and prints that file when the provider refuses its children as not a folder`() {
        Files.writeString(dir.resolve("a.txt"), "hi")
        val remote = TestScratch.directory("ls-ground-truth-remote")
        Files.writeString(
            dir.resolve("config.toml"),
            """
            |[providers.lstest]
            |type = "localfs"
            |sync_root = "${dir.resolve("root").toString().replace('\\', '/')}"
            |root_path = "${remote.toString().replace('\\', '/')}"
            """.trimMargin(),
        )
        val main =
            object : Main() {
                override fun createProvider(): CloudProvider = oneDriveShaped(notAFolder())
            }
        val code = CommandLine(main).execute("-c", dir.toString(), "-p", "lstest", "ls", "--live", "/a.txt")
        assertEquals(0, code, err.toString(Charsets.UTF_8))
        val stdout = out.toString(Charsets.UTF_8)
        assertEquals(1, stdout.lines().count { it.isNotBlank() }, stdout)
        assertTrue(stdout.startsWith("a.txt"), stdout)
    }

    @Test
    fun `ls --live on a missing path exits 1 with the command's own wording`() {
        val remote = TestScratch.directory("ls-ground-truth-remote")
        Files.writeString(
            dir.resolve("config.toml"),
            """
            |[providers.lstest]
            |type = "localfs"
            |sync_root = "${dir.resolve("root").toString().replace('\\', '/')}"
            |root_path = "${remote.toString().replace('\\', '/')}"
            """.trimMargin(),
        )
        val code = CommandLine(Main()).execute("-c", dir.toString(), "-p", "lstest", "ls", "--live", "/missing")
        assertEquals(1, code)
        assertTrue(err.toString(Charsets.UTF_8).contains("ls: no such remote path: /missing"), err.toString(Charsets.UTF_8))
        assertFalse(err.toString(Charsets.UTF_8).contains("Error:"), err.toString(Charsets.UTF_8))
    }

    private fun writeLiveProfile(): Path {
        val remote = TestScratch.directory("ls-ground-truth-remote")
        Files.writeString(
            dir.resolve("config.toml"),
            """
            |[providers.lstest]
            |type = "localfs"
            |sync_root = "${dir.resolve("root").toString().replace('\\', '/')}"
            |root_path = "${remote.toString().replace('\\', '/')}"
            """.trimMargin(),
        )
        return remote
    }

    // #1457 item 1: the live listing looks like the daemon view's, which says where it comes from; this one says it can lag.
    @Test
    fun `ls --live prints the lag note once on stderr and nothing else there`() {
        Files.writeString(writeLiveProfile().resolve("a.txt"), "hi")
        val code = CommandLine(Main()).execute("-c", dir.toString(), "-p", "lstest", "ls", "--live", "/")
        assertEquals(0, code, err.toString(Charsets.UTF_8))
        assertEquals(LsCommand.LIVE_LISTING_NOTE, err.toString(Charsets.UTF_8).trim())
        assertEquals(1, err.toString(Charsets.UTF_8).lines().count { it.isNotBlank() })
    }

    @Test
    fun `ls --live keeps stdout to the listing`() {
        Files.writeString(writeLiveProfile().resolve("a.txt"), "hi")
        assertEquals(0, CommandLine(Main()).execute("-c", dir.toString(), "-p", "lstest", "ls", "--live", "/"))
        val stdout = out.toString(Charsets.UTF_8)
        assertEquals(1, stdout.lines().count { it.isNotBlank() }, stdout)
        assertTrue(stdout.startsWith("a.txt"), stdout)
        assertFalse(stdout.contains("lag"), stdout)
    }

    @Test
    fun `ls --live on a missing path carries the lag note too, once`() {
        writeLiveProfile()
        assertEquals(1, CommandLine(Main()).execute("-c", dir.toString(), "-p", "lstest", "ls", "--live", "/missing"))
        val stderr = err.toString(Charsets.UTF_8)
        assertEquals(1, Regex(Regex.escape(LsCommand.LIVE_LISTING_NOTE)).findAll(stderr).count(), stderr)
        assertTrue(stderr.contains("ls: no such remote path: /missing"), stderr)
    }

    @Test
    fun `ls without --live and without a daemon prints no lag note`() {
        Files.writeString(writeLiveProfile().resolve("a.txt"), "hi")
        assertEquals(0, CommandLine(Main()).execute("-c", dir.toString(), "-p", "lstest", "ls", "/"))
        assertEquals("", err.toString(Charsets.UTF_8))
    }

    @Test
    fun `the live note says the listing can lag and names no path`() {
        assertTrue(LsCommand.LIVE_LISTING_NOTE.startsWith("ls: (live listing from the provider"), LsCommand.LIVE_LISTING_NOTE)
        assertTrue(LsCommand.LIVE_LISTING_NOTE.contains("lag"), LsCommand.LIVE_LISTING_NOTE)
    }

    @Test
    fun `the daemon-view note goes to stderr only`() {
        val view = DaemonLsView.Listing(listOf(ViewEntryParsed("/a.txt", 5, 1000, isFolder = false)))
        assertEquals(0, LsCommand().serveDaemonView("/", view))
        val stdout = out.toString(Charsets.UTF_8)
        assertTrue(stdout.startsWith("a.txt"), "stdout is the listing alone: $stdout")
        assertFalse(stdout.contains("daemon view"), stdout)
        assertEquals(LsCommand.DAEMON_VIEW_NOTE, err.toString(Charsets.UTF_8).trim())
    }

    @Test
    fun `the daemon view's missing path also carries the note`() {
        assertEquals(1, LsCommand().serveDaemonView("/gone", DaemonLsView.NoSuchPath))
        val stderr = err.toString(Charsets.UTF_8)
        assertTrue(stderr.contains(LsCommand.DAEMON_VIEW_NOTE) && stderr.contains("ls: no such remote path: /gone"), stderr)
        assertEquals("", out.toString(Charsets.UTF_8))
    }

    @Test
    fun `an undecidable daemon view prints nothing and falls through to live`() {
        assertNull(LsCommand().serveDaemonView("/x", DaemonLsView.Undecidable))
        assertEquals("", err.toString(Charsets.UTF_8) + out.toString(Charsets.UTF_8))
    }
}
