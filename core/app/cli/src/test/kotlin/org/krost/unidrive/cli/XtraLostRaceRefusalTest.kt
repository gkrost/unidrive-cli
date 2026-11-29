package org.krost.unidrive.cli

import org.junit.Assume.assumeTrue
import org.krost.unidrive.io.XTRA_PASSPHRASE_ENV
import org.krost.unidrive.testing.TestScratch
import org.krost.unidrive.xtra.XtraAgeKeyStore
import org.krost.unidrive.xtra.XtraKeyManager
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1066: a key verb whose run loses a race to another run answers it itself. The other run is simulated where the verb
 * asks for the X-tra passphrase, which is after the verb's own existence check: `init-age`, `import-age` and `init-tink`
 * meet the key file the other run installed (the store's create-new refusal), `export-age` meets a file that landed at
 * its destination. `export-key` asks for no passphrase; a dangling link at the destination is what its existence check
 * misses (`Files.exists` follows the link). `change-passphrase` (#1065) meets a key file another run replaced after the verb
 * loaded the key, simulated at its new-passphrase prompt.
 */
class XtraLostRaceRefusalTest {
    private val pass = "lost-race-pass-1234"
    private val dir: Path = TestScratch.directory("xtra-lost-race")
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        dir.toFile().deleteRecursively()
    }

    /** Runs the CLI; [otherRun] runs once, when the verb first asks for the X-tra passphrase. */
    private fun run(
        vararg args: String,
        otherRun: () -> Unit = {},
    ): Int {
        var ran = false
        out.reset()
        err.reset()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        val main = Main().also { m ->
            m.passphraseSourcesFactory = {
                PassphraseSources(
                    env = { name ->
                        if (name == XTRA_PASSPHRASE_ENV && !ran) {
                            ran = true
                            otherRun()
                        }
                        if (name == XTRA_PASSPHRASE_ENV) pass else null
                    },
                    consolePresent = { false },
                )
            }
        }
        val code = CommandLine(main).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        System.setOut(originalOut)
        System.setErr(originalErr)
        return code
    }

    /** Runs `xtra change-passphrase --algorithm [algorithm]` on a scripted console; [otherRun] runs after the key's load. */
    private fun changePassphrase(
        algorithm: String,
        otherRun: () -> Unit,
    ): Int {
        out.reset()
        err.reset()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        val cmd = CommandLine(Main())
        cmd.subcommands.getValue("xtra").subcommands.getValue("change-passphrase")
            .getCommand<XtraChangePassphraseCommand>().consoleSource = {
            object : WizardConsole {
                override fun readLine(): String? = null

                override fun readPassword(prompt: String): CharArray {
                    if (prompt.startsWith("New passphrase")) otherRun()
                    return (if (prompt.startsWith("Current")) pass else "changed-pass-5678").toCharArray()
                }
            }
        }
        val code = cmd.execute("-c", dir.toString(), "xtra", "change-passphrase", "--algorithm", algorithm)
        System.out.flush()
        System.err.flush()
        System.setOut(originalOut)
        System.setErr(originalErr)
        return code
    }

    private fun errText(): String = err.toString(Charsets.UTF_8)

    /** The verb's own answer: one `Error:` line, no exception escaping to picocli's stack trace. */
    private fun assertOwnRefusal(code: Int) {
        assertEquals(1, code, errText())
        assertTrue(errText().startsWith("Error: "), errText())
        assertFalse(errText().contains("\tat "), "no stack trace: ${errText()}")
    }

    @Test
    fun `init-age that loses the race to another run prints its refusal and exits 1, the other identity stands`() {
        val keyPath = dir.resolve("xtra-age.key")
        var winner = ""
        val code = run("xtra", "init-age") {
            XtraAgeKeyStore(keyPath).generate(pass.toCharArray())
            winner = XtraAgeKeyStore(keyPath).exportIdentity(pass.toCharArray())
        }

        assertOwnRefusal(code)
        assertEquals(winner, XtraAgeKeyStore(keyPath).exportIdentity(pass.toCharArray()))
    }

    @Test
    fun `import-age that loses the race to another run prints its refusal and exits 1, the other identity stands`() {
        val keyPath = dir.resolve("xtra-age.key")
        val input = TestScratch.directory("xtra-lost-race-input")
        val source = XtraAgeKeyStore(input.resolve("source-age.key")).also { it.generate(pass.toCharArray()) }
        Files.writeString(input.resolve("xtra-age-identity.txt"), source.exportIdentity(pass.toCharArray()))
        var winner = ""
        val code = run("xtra", "import-age", "--input", input.toString()) {
            XtraAgeKeyStore(keyPath).generate(pass.toCharArray())
            winner = XtraAgeKeyStore(keyPath).exportIdentity(pass.toCharArray())
        }

        assertOwnRefusal(code)
        assertEquals(winner, XtraAgeKeyStore(keyPath).exportIdentity(pass.toCharArray()))
    }

    @Test
    fun `init-tink that loses the race to another run prints its refusal and exits 1, the other keyset stands`() {
        val keyPath = dir.resolve(XtraAlgorithm.TINK_AES_GCM.keyFileName)
        var winner = ByteArray(0)
        val code = run("xtra", "init-tink") {
            XtraTinkKeyStore(keyPath).generate(pass.toCharArray())
            winner = Files.readAllBytes(keyPath)
        }

        assertOwnRefusal(code)
        assertTrue(winner.contentEquals(Files.readAllBytes(keyPath)))
    }

    @Test
    fun `export-age onto a file that lands after its check refuses and leaves that file`() {
        XtraAgeKeyStore(dir.resolve("xtra-age.key")).generate(pass.toCharArray())
        val backup = TestScratch.directory("xtra-lost-race-backup")
        val dest = backup.resolve("xtra-age-identity.txt")

        val code = run("xtra", "export-age", "--output", backup.toString()) { Files.writeString(dest, "stale") }

        assertEquals(1, code, errText())
        assertTrue(errText().contains("already exists"), errText())
        assertEquals("stale", Files.readString(dest))
    }

    @Test
    fun `export-key onto an ordinary file refuses and leaves the file`() {
        XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).generate(pass.toCharArray())
        val backup = TestScratch.directory("xtra-lost-race-file")
        val dest = backup.resolve("xtra-sym.key")
        Files.writeString(dest, "an earlier backup")

        val code = run("xtra", "export-key", "--output", backup.toString())

        assertEquals(1, code, errText())
        assertTrue(errText().contains("already exists"), errText())
        assertEquals("an earlier backup", Files.readString(dest))
    }

    @Test
    fun `export-key onto a dangling link refuses and leaves the link`() {
        XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).generate(pass.toCharArray())
        val backup = TestScratch.directory("xtra-lost-race-link")
        val dest = backup.resolve("xtra-sym.key")
        val nowhere = backup.resolve("nowhere")
        val made = runCatching { Files.createSymbolicLink(dest, nowhere) }
        assumeTrue("symbolic links are not available here", made.isSuccess)

        val code = run("xtra", "export-key", "--output", backup.toString())

        assertEquals(1, code, errText())
        assertTrue(errText().contains("already exists"), errText())
        assertTrue(Files.isSymbolicLink(dest), "the link is left as it was")
        assertFalse(Files.exists(nowhere), "nothing was written through the link")
    }

    @Test
    fun `change-passphrase aes-gcm-sym whose key file another run replaced after the load prints its refusal and exits 1`() {
        val keyPath = dir.resolve(XtraAlgorithm.AES_GCM_SYM.keyFileName)
        XtraSymmetricKeyStore(keyPath).generate(pass.toCharArray())
        var winner = ByteArray(0)
        val code = changePassphrase("aes-gcm-sym") {
            Files.delete(keyPath)
            XtraSymmetricKeyStore(keyPath).generate(pass.toCharArray())
            winner = Files.readAllBytes(keyPath)
        }

        assertOwnRefusal(code)
        assertTrue(winner.contentEquals(Files.readAllBytes(keyPath)), "the other run's key stands")
    }

    @Test
    fun `change-passphrase aes-gcm whose key file another run replaced after the load prints its refusal and exits 1`() {
        val keyPath = dir.resolve(XtraAlgorithm.AES_GCM.keyFileName)
        XtraKeyManager(keyPath).generate(pass.toCharArray())
        var winner = ByteArray(0)
        val code = changePassphrase("aes-gcm") {
            Files.delete(keyPath)
            XtraKeyManager(keyPath).generate(pass.toCharArray())
            winner = Files.readAllBytes(keyPath)
        }

        assertOwnRefusal(code)
        assertTrue(winner.contentEquals(Files.readAllBytes(keyPath)), "the other run's key stands")
    }
}
