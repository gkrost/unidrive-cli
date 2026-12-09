package org.krost.unidrive.cli

import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.sync.RawProvider
import org.krost.unidrive.xtra.XtraAgeKeyStore
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import org.krost.unidrive.xtra.XtraTinkKeyStore
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine

class XtraProviderWiringTest {

    // An age-v1 profile owns its key material end-to-end: the identity store is the only key file it needs, so
    // the wiring must not ask for the RSA pair — no xtra.key exists anywhere in the config dir (the wiring that
    // demanded one exited here), and none may be constructed or loaded behind the provider it hands back.
    @Test
    fun `an age-v1 profile wires without an RSA key file`() {
        val dir = TestScratch.directory("xtra-wiring-test")
        val tokens = Files.createDirectories(dir.resolve("tokens"))
        XtraAgeKeyStore(tokens.resolve("xtra-age.key")).generate("testpass1234".toCharArray())

        val wired = Main().wrapWithXtra(
            RawProvider(type = "localfs", mode = "mount", xtra_encryption = true, xtra_algorithm = "age-v1"),
            FakeCloudProvider(),
            tokens.resolve("token.json"),
        )

        assertNotNull(wired)
    }

    // The tink algorithm owns its key material the same way: the keyset file is the only key it needs.
    @Test
    fun `a tink-aes-gcm profile wires with only the keyset file`() {
        val dir = TestScratch.directory("xtra-wiring-tink-test")
        val tokens = Files.createDirectories(dir.resolve("tokens"))
        XtraTinkKeyStore(tokens.resolve("xtra-tink.key")).generate("testpass1234".toCharArray())

        val wired = Main().wrapWithXtra(
            RawProvider(type = "localfs", mode = "mount", xtra_encryption = true, xtra_algorithm = "tink-aes-gcm"),
            FakeCloudProvider(),
            tokens.resolve("token.json"),
        )

        assertNotNull(wired)
    }

    // ── #1363: the no-passphrase-source refusal names the caller's reason for needing the passphrase ──

    /**
     * Runs an `xtra` key verb against an empty config dir (no profile, no config.toml — the restore-on-a-new-machine
     * case) with no passphrase source, capturing what the refusal prints. [setup] lays down the key files the verb
     * needs and answers its arguments after "xtra". Returns exit code, stdout, stderr.
     */
    private fun runVerbWithoutPassphraseSource(
        nonInteractive: Boolean = false,
        setup: (java.nio.file.Path) -> Array<String> = { emptyArray() },
    ): Triple<Int, String, String> {
        val dir = TestScratch.directory("xtra-wiring-verb-reason")
        val verbArgs = setup(dir)
        val cfg = Files.createDirectories(dir.resolve("cfg"))
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        val code = try {
            val main = Main().also { m ->
                if (nonInteractive) m.nonInteractive = true
                m.passphraseSourcesFactory = { PassphraseSources(env = { null }, consolePresent = { false }) }
            }
            val cmd = CommandLine(main)
            cmd.executionExceptionHandler = cliExecutionExceptionHandler
            cmd.execute("-c", cfg.toString(), "xtra", *verbArgs)
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun importKeyWithoutPassphraseSource(nonInteractive: Boolean): Triple<Int, String, String> =
        runVerbWithoutPassphraseSource(nonInteractive) { dir ->
            val input = Files.createDirectories(dir.resolve("backup"))
            XtraSymmetricKeyStore(input.resolve("xtra-sym.key")).generate("importpass123".toCharArray())
            arrayOf("import-key", "--input", input.toString())
        }

    /** The refusal names the caller's reason, the sources as today, no doubled parenthesis; the hint line stays. */
    private fun assertRefusalNamesItsReason(err: String, reason: String) {
        assertContains(
            err,
            "Error: $reason but no passphrase is available: no passphrase source is available (an environment variable",
        )
        assertFalse(err.contains("xtra_encryption"), "nothing has xtra_encryption on: $err")
        assertFalse(err.contains("))"), "the doubled parenthesis is gone: $err")
        assertContains(err, "Configure UNIDRIVE_XTRA_PASS, a systemd credential named unidrive-xtra-pass")
    }

    @Test
    fun `an import-key without a passphrase source blames the import, not a profile's xtra_encryption`() {
        val (code, _, err) = importKeyWithoutPassphraseSource(nonInteractive = false)
        assertEquals(1, code, err)
        assertRefusalNamesItsReason(err, "importing an X-tra key needs its passphrase to check it")
        assertContains(err, "Error: no X-tra passphrase available")
    }

    @Test
    fun `a non-interactive import-key refusal names the import as the reason, not xtra_encryption`() {
        val (code, _, err) = importKeyWithoutPassphraseSource(nonInteractive = true)
        assertEquals(1, code, err)
        assertContains(
            err,
            "importing an X-tra key needs its passphrase to check it but no passphrase is available",
        )
        assertContains(err, "set UNIDRIVE_XTRA_PASS, a systemd credential named unidrive-xtra-pass")
        assertFalse(err.contains("xtra_encryption"), "nothing has xtra_encryption on: there is no profile: $err")
        assertFalse(err.contains("))"), "the doubled parenthesis is gone: $err")
    }

    @Test
    fun `an init without a passphrase source names sealing the key, not xtra_encryption`() {
        val (code, _, err) = runVerbWithoutPassphraseSource { arrayOf("init") }
        assertEquals(1, code, err)
        assertRefusalNamesItsReason(err, "generating an X-tra key needs a passphrase to seal it")
        assertContains(err, "Error: no X-tra passphrase available")
    }

    @Test
    fun `an init-age without a passphrase source names sealing the identity, not xtra_encryption`() {
        val (code, _, err) = runVerbWithoutPassphraseSource { arrayOf("init-age") }
        assertEquals(1, code, err)
        assertRefusalNamesItsReason(err, "generating an age identity needs a passphrase to seal it")
        assertContains(err, "Error: no X-tra passphrase available")
    }

    @Test
    fun `an init-tink without a passphrase source names sealing the keyset, not xtra_encryption`() {
        val (code, _, err) = runVerbWithoutPassphraseSource { arrayOf("init-tink") }
        assertEquals(1, code, err)
        assertRefusalNamesItsReason(err, "generating a tink keyset needs a passphrase to seal it")
        assertContains(err, "Error: no X-tra passphrase available")
    }

    @Test
    fun `an import-age without a passphrase source names sealing the identity, not xtra_encryption`() {
        val (code, _, err) = runVerbWithoutPassphraseSource { dir ->
            val input = Files.createDirectories(dir.resolve("backup"))
            val store = XtraAgeKeyStore(input.resolve("xtra-age.key"))
            store.generate("import-age-pass123".toCharArray())
            Files.writeString(input.resolve("xtra-age-identity.txt"), store.exportIdentity("import-age-pass123".toCharArray()))
            arrayOf("import-age", "--input", input.toString())
        }
        assertEquals(1, code, err)
        assertRefusalNamesItsReason(err, "importing an age identity needs the installation's passphrase to seal it")
        assertContains(err, "Error: no X-tra passphrase available")
    }

    @Test
    fun `an export-age without a passphrase source names decrypting the identity, not xtra_encryption`() {
        val (code, _, err) = runVerbWithoutPassphraseSource { dir ->
            val cfg = Files.createDirectories(dir.resolve("cfg"))
            XtraAgeKeyStore(cfg.resolve("xtra-age.key")).generate("export-age-pass1".toCharArray())
            Files.createDirectories(dir.resolve("safe"))
            arrayOf("export-age", "--output", dir.resolve("safe").toString())
        }
        assertEquals(1, code, err)
        assertRefusalNamesItsReason(err, "exporting an age identity needs the installation's passphrase to decrypt it")
        assertContains(err, "Error: no X-tra passphrase available")
    }

    @Test
    fun `a profile open without a passphrase source keeps the xtra_encryption reason`() {
        val dir = TestScratch.directory("xtra-wiring-default-reason")
        val main = Main().apply {
            configDir = dir.toString()
            nonInteractive = true
            passphraseSourcesFactory = { PassphraseSources(env = { null }, consolePresent = { false }) }
        }

        val e = assertFailsWith<LifecycleError> { main.xtraPassphrase() }

        assertEquals(
            "xtra_encryption is on but no passphrase is available: no passphrase source is available " +
                "(an environment variable, a systemd credential named unidrive-xtra-pass, [general] unlock_helper, " +
                "or an attached console); set UNIDRIVE_XTRA_PASS, a systemd credential named unidrive-xtra-pass, " +
                "`unidrive vault xtra-set`, or [general] unlock_helper",
            e.message,
        )
    }
}
