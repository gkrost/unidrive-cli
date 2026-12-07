package org.krost.unidrive.cli

import org.krost.unidrive.io.XTRA_PASSPHRASE_ENV
import org.krost.unidrive.testing.TestScratch
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The `xtra import-key` probe file is created owner-only and removed (gkrost/unidrive-cli#1046 item 11a). */
class XtraImportProbeTest {
    private val pass = "import-probe-pass-1234"
    private lateinit var dir: Path
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("xtra-import-probe")
    }

    @AfterTest
    fun tearDown() {
        XtraImportProbe.onCreated = {}
        System.setOut(originalOut)
        System.setErr(originalErr)
        dir.toFile().deleteRecursively()
    }

    private fun importKey(input: Path): Int {
        System.setOut(PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8))
        System.setErr(PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8))
        val main =
            Main().also {
                it.passphraseSourcesFactory = {
                    PassphraseSources(env = { name -> if (name == XTRA_PASSPHRASE_ENV) pass else null }, consolePresent = { false })
                }
            }
        return CommandLine(main).execute("-c", dir.resolve("cfg").toString(), "xtra", "import-key", "--input", input.toString())
    }

    private fun backupWithKey(): Path {
        val backup = Files.createDirectories(dir.resolve("backup"))
        XtraSymmetricKeyStore(backup.resolve("xtra-sym.key")).generate(pass.toCharArray())
        return backup
    }

    @Test
    fun `the import probe is created through the owner-only helper and removed afterwards`() {
        Files.createDirectories(dir.resolve("cfg"))
        val seen = mutableListOf<Path>()
        var perms: String? = null
        XtraImportProbe.onCreated = {
            seen.add(it)
            if (it.fileSystem.supportedFileAttributeViews().contains("posix")) {
                perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(it))
            }
        }
        assertEquals(0, importKey(backupWithKey()))
        val probe = seen.single()
        assertFalse(Files.exists(probe), "the probe is deleted")
        perms?.let { assertEquals("rw-------", it) }
    }

    @Test
    fun `a probe that is not a key is refused and the probe is still removed`() {
        Files.createDirectories(dir.resolve("cfg"))
        val seen = mutableListOf<Path>()
        XtraImportProbe.onCreated = { seen.add(it) }
        val backup = Files.createDirectories(dir.resolve("backup"))
        Files.writeString(backup.resolve("xtra-sym.key"), "XSYM-but-not-a-key")
        assertEquals(1, importKey(backup))
        assertFalse(Files.exists(dir.resolve("cfg").resolve("xtra-sym.key")), "the local key is untouched")
        assertTrue(seen.size == 1 && !Files.exists(seen.single()), "the probe is deleted")
    }

    @Test
    fun `two probes never share a path`() {
        val tmp = Files.createDirectories(dir.resolve("tmp"))
        val a = XtraImportProbe.create(byteArrayOf(1), tmp)
        val b = XtraImportProbe.create(byteArrayOf(2), tmp)
        assertTrue(a != b)
        assertEquals(1, Files.readAllBytes(a).single().toInt())
    }
}
