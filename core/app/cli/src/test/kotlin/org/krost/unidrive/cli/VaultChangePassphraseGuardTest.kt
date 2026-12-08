package org.krost.unidrive.cli

import org.krost.unidrive.sync.PresenceProofs
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import javax.crypto.AEADBadTagException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `vault change-passphrase` behind `[general] require_presence` (gkrost/unidrive-cli#1325): the re-key asks for a
 * presence proof through the unlock helper's `sign` op, target `vault.change_passphrase` over no parameters (the vault
 * of this config dir), and the current passphrase is checked before the presence prompt, as the console mode checks it
 * before its prompts.
 */
class VaultChangePassphraseGuardTest {
    private lateinit var dir: Path
    private lateinit var presence: PresenceFixture
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err
    private val originalIn = System.`in`
    private val pass = "vault-pass-123"
    private val newPass = "new-pass-4567"

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("vault-rekey-guard")
        presence = PresenceFixture(dir)
        presence.enroll("work")
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        System.setIn(originalIn)
        presence.close()
        dir.toFile().deleteRecursively()
    }

    private fun toml(p: Path) = p.toString().replace('\\', '/')

    private fun writeConfig(policy: String?) {
        Files.createDirectories(dir.resolve("roots").resolve("work"))
        Files.createDirectories(dir.resolve("remote"))
        Files.writeString(
            dir.resolve("config.toml"),
            presence.general(policy) +
                """
                [providers.work]
                type = "localfs"
                mode = "mount"
                sync_root = "${toml(dir.resolve("roots").resolve("work"))}"
                root_path = "${toml(dir.resolve("remote"))}"
                """.trimIndent() + "\n",
        )
    }

    private fun initVault() = assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "$pass\n"), err.toString())

    /** The vault of [dir], keyed to the new passphrase only once a re-key ran. */
    private val vault get() = Vault(dir.resolve("vault.enc"))

    private fun rekey(
        old: String = pass,
        json: Boolean = true,
    ): Int {
        val args =
            buildList {
                addAll(listOf("vault", "change-passphrase"))
                if (json) add("--json")
                addAll(listOf("--passphrase-stdin", "--new-passphrase-stdin"))
            }
        return run(*args.toTypedArray(), stdin = "$old\n$newPass\n")
    }

    private fun run(
        vararg args: String,
        stdin: String = "",
    ): Int {
        out.reset()
        err.reset()
        System.setIn(ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)))
        try {
            val c = CommandLine(Main())
            c.executionExceptionHandler = cliExecutionExceptionHandler
            return c.execute("-c", dir.toString(), *args)
        } finally {
            System.setIn(originalIn)
        }
    }

    @Test
    fun a_rekey_refuses_without_a_proof() {
        writeConfig("destructive")
        initVault()
        assertEquals(1, rekey())
        assertTrue("presence_unavailable" in out.toString(Charsets.UTF_8), out.toString())
        vault.read(pass.toCharArray())
        assertFailsWith<AEADBadTagException> { vault.read(newPass.toCharArray()) }
    }

    @Test
    fun a_rekey_runs_with_a_proof_over_an_empty_params_hash() {
        writeConfig("destructive")
        initVault()
        presence.approves()
        assertEquals(0, rekey(), err.toString())
        vault.read(newPass.toCharArray())
        val message = String(presence.messages.single())
        assertEquals(
            String(
                PresenceProofs.message(
                    "work",
                    "vault.change_passphrase",
                    PresenceProofs.paramsHash(kotlinx.serialization.json.JsonObject(emptyMap())),
                    message.substringAfterLast('|'),
                ),
            ),
            message,
        )
    }

    @Test
    fun a_declined_prompt_rekeys_nothing() {
        writeConfig("destructive")
        initVault()
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("declined") }
        assertEquals(1, rekey())
        assertTrue("presence_declined" in out.toString(Charsets.UTF_8), out.toString())
        vault.read(pass.toCharArray())
        assertFailsWith<AEADBadTagException> { vault.read(newPass.toCharArray()) }
    }

    @Test
    fun a_wrong_passphrase_is_refused_before_the_presence_prompt() {
        writeConfig("destructive")
        initVault()
        presence.mustNotBeCalled()
        assertEquals(1, rekey(old = "not-the-vault-pass"))
        assertTrue("vault_bad_passphrase" in out.toString(Charsets.UTF_8), out.toString())
        vault.read(pass.toCharArray())
    }

    @Test
    fun policy_off_keeps_change_passphrase_as_it_was() {
        writeConfig("off")
        initVault()
        presence.mustNotBeCalled()
        assertEquals(0, rekey(), err.toString())
        vault.read(newPass.toCharArray())
    }

    @Test
    fun a_console_mode_rekey_refuses_without_a_proof() {
        writeConfig("destructive")
        initVault()
        assertEquals(1, rekey(json = false), err.toString())
        assertTrue("presence proof" in err.toString(Charsets.UTF_8), err.toString())
        vault.read(pass.toCharArray())
        assertFailsWith<AEADBadTagException> { vault.read(newPass.toCharArray()) }
    }
}
