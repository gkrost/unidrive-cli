package org.krost.unidrive.cli

import org.krost.unidrive.testing.TestScratch
import org.krost.unidrive.xtra.XtraAgeKeyStore
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import org.krost.unidrive.xtra.XtraTinkKeyStore
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1322 (review round 3): the `xtra` verbs that resolve the X-tra passphrase through the chain —
 * `init` (aes-gcm-sym), `import-key`, `init-age`, `export-age`, `import-age`, `init-tink` — zero it once its use
 * answered, on the success path and on a failing call. The double is the chain's console read: it hands the verb a
 * fresh array per read and keeps its reference, so the assertions answer whether the verb zeroed what it was handed.
 * If these tests are removed or loosened, each of these verbs leaves the X-tra passphrase in the heap for the rest
 * of the process.
 */
class XtraCommandPassphraseZeroingTest {
    private val pass = "zeroing-pass-1234"
    private val dir: Path = TestScratch.directory("xtra-cmd-zero")
    private val handed = mutableListOf<CharArray>()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        dir.toFile().deleteRecursively()
    }

    /** Runs the CLI with the console read as the only passphrase source; [onRead] runs before each read answers. */
    private fun run(
        vararg args: String,
        answer: String = pass,
        onRead: () -> Unit = {},
    ): Int {
        err.reset()
        System.setOut(PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        val main = Main().also { m ->
            m.passphraseSourcesFactory = {
                PassphraseSources(
                    env = { null },
                    consolePresent = { true },
                    consoleRead = {
                        onRead()
                        answer.toCharArray().also { handed += it }
                    },
                )
            }
        }
        val code = CommandLine(main).execute("-c", dir.toString(), *args)
        System.setOut(originalOut)
        System.setErr(originalErr)
        return code
    }

    private fun assertHandedZeroed(what: String) {
        assertTrue(handed.isNotEmpty(), "the verb read the passphrase through the chain: ${err.toString(Charsets.UTF_8)}")
        assertTrue(handed.all { array -> array.all { it == '\u0000' } }, what)
    }

    @Test
    fun `xtra init zeroes the passphrase it generated the symmetric key under`() {
        assertEquals(0, run("xtra", "init"), err.toString(Charsets.UTF_8))

        assertTrue(XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).opens(pass.toCharArray()))
        assertHandedZeroed("the passphrase is zeroed after the generate answered")
    }

    @Test
    fun `xtra init that loses the race to another run still zeroes the passphrase`() {
        val keyPath = dir.resolve("xtra-sym.key")

        val code = run("xtra", "init") { if (!Files.exists(keyPath)) XtraSymmetricKeyStore(keyPath).generate(pass.toCharArray()) }

        assertEquals(1, code, err.toString(Charsets.UTF_8))
        assertHandedZeroed("the passphrase is zeroed even when the generate is refused")
    }

    @Test
    fun `import-key zeroes the passphrase once the probe load answered`() {
        val input = TestScratch.directory("xtra-cmd-zero-import")
        XtraSymmetricKeyStore(input.resolve("xtra-sym.key")).generate(pass.toCharArray())

        assertEquals(0, run("xtra", "import-key", "--input", input.toString()), err.toString(Charsets.UTF_8))

        assertTrue(XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).opens(pass.toCharArray()))
        assertHandedZeroed("the passphrase is zeroed after the probe load answered")
    }

    @Test
    fun `import-key whose probe load fails still zeroes the passphrase`() {
        val input = TestScratch.directory("xtra-cmd-zero-import-fail")
        XtraSymmetricKeyStore(input.resolve("xtra-sym.key")).generate(pass.toCharArray())

        val code = run("xtra", "import-key", "--input", input.toString(), answer = "another-pass-5678")

        assertEquals(1, code, err.toString(Charsets.UTF_8))
        assertTrue(Files.notExists(dir.resolve("xtra-sym.key")), "nothing was imported")
        assertHandedZeroed("the passphrase is zeroed even when the probe load throws")
    }

    @Test
    fun `init-age zeroes the passphrase it generated the identity under`() {
        assertEquals(0, run("xtra", "init-age"), err.toString(Charsets.UTF_8))

        assertTrue(XtraAgeKeyStore(dir.resolve("xtra-age.key")).opens(pass.toCharArray()))
        assertHandedZeroed("the passphrase is zeroed after the generate answered")
    }

    @Test
    fun `init-age that loses the race to another run still zeroes the passphrase`() {
        val keyPath = dir.resolve("xtra-age.key")

        val code = run("xtra", "init-age") { if (!Files.exists(keyPath)) XtraAgeKeyStore(keyPath).generate(pass.toCharArray()) }

        assertEquals(1, code, err.toString(Charsets.UTF_8))
        assertHandedZeroed("the passphrase is zeroed even when the generate is refused")
    }

    @Test
    fun `export-age zeroes the passphrase once the identity was exported`() {
        XtraAgeKeyStore(dir.resolve("xtra-age.key")).generate(pass.toCharArray())
        val backup = TestScratch.directory("xtra-cmd-zero-export")

        assertEquals(0, run("xtra", "export-age", "--output", backup.toString()), err.toString(Charsets.UTF_8))

        assertTrue(Files.exists(backup.resolve("xtra-age-identity.txt")))
        assertHandedZeroed("the passphrase is zeroed after the export answered")
    }

    @Test
    fun `export-age under a wrong passphrase still zeroes it`() {
        XtraAgeKeyStore(dir.resolve("xtra-age.key")).generate(pass.toCharArray())
        val backup = TestScratch.directory("xtra-cmd-zero-export-fail")

        val code = run("xtra", "export-age", "--output", backup.toString(), answer = "another-pass-5678")

        assertNotEquals(0, code, err.toString(Charsets.UTF_8))
        assertTrue(Files.notExists(backup.resolve("xtra-age-identity.txt")), "nothing was exported")
        assertHandedZeroed("the passphrase is zeroed even when the identity load throws")
    }

    @Test
    fun `import-age zeroes the passphrase once the identity was installed`() {
        val input = TestScratch.directory("xtra-cmd-zero-import-age")
        val source = XtraAgeKeyStore(input.resolve("source-age.key")).also { it.generate(pass.toCharArray()) }
        Files.writeString(input.resolve("xtra-age-identity.txt"), source.exportIdentity(pass.toCharArray()))

        assertEquals(0, run("xtra", "import-age", "--input", input.toString()), err.toString(Charsets.UTF_8))

        assertTrue(XtraAgeKeyStore(dir.resolve("xtra-age.key")).opens(pass.toCharArray()))
        assertHandedZeroed("the passphrase is zeroed after the install answered")
    }

    @Test
    fun `import-age whose probe refuses the file still zeroes the passphrase`() {
        val input = TestScratch.directory("xtra-cmd-zero-import-age-fail")
        Files.writeString(input.resolve("xtra-age-identity.txt"), "not an age identity")

        val code = run("xtra", "import-age", "--input", input.toString())

        assertEquals(1, code, err.toString(Charsets.UTF_8))
        assertTrue(Files.notExists(dir.resolve("xtra-age.key")), "nothing was imported")
        assertHandedZeroed("the passphrase is zeroed even when the probe refuses the file")
    }

    @Test
    fun `init-tink zeroes the passphrase it generated the keyset under`() {
        assertEquals(0, run("xtra", "init-tink"), err.toString(Charsets.UTF_8))

        assertTrue(XtraTinkKeyStore(dir.resolve(XtraAlgorithm.TINK_AES_GCM.keyFileName)).opens(pass.toCharArray()))
        assertHandedZeroed("the passphrase is zeroed after the generate answered")
    }

    @Test
    fun `init-tink that loses the race to another run still zeroes the passphrase`() {
        val keyPath = dir.resolve(XtraAlgorithm.TINK_AES_GCM.keyFileName)

        val code = run("xtra", "init-tink") { if (!Files.exists(keyPath)) XtraTinkKeyStore(keyPath).generate(pass.toCharArray()) }

        assertEquals(1, code, err.toString(Charsets.UTF_8))
        assertHandedZeroed("the passphrase is zeroed even when the generate is refused")
    }
}
