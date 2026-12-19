package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
    fun a_rekey_json_refusal_for_a_profile_without_an_anchor_carries_presence_not_enrolled() {
        writeConfig("destructive")
        initVault()
        Files.delete(dir.resolve("work").resolve(PresenceProofs.ANCHOR_FILE))
        presence.mustNotBeCalled()
        assertEquals(1, rekey())
        val text = out.toString(Charsets.UTF_8).trim()
        val obj = Json.parseToJsonElement(text.lines().last()).jsonObject
        assertEquals(JsonPrimitive(false), obj["ok"], text)
        assertEquals(JsonPrimitive("presence_not_enrolled"), obj["error"], text)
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

    @Test
    fun the_preliminary_check_never_runs_with_presence_off() {
        writeConfig("off")
        var checks = 0
        val proof = CliPresence.proofFor(dir, { "work" }, "vault.change_passphrase", kotlinx.serialization.json.JsonObject(emptyMap()), beforePrompt = { checks++ })
        assertEquals(null, proof)
        assertEquals(0, checks)
    }

    @Test
    fun the_preliminary_check_runs_before_the_helper_when_a_proof_is_asked() {
        writeConfig("destructive")
        val order = mutableListOf<String>()
        CliPresenceHooks.sign = { _, _, _ -> order += "helper"; UnlockHelper.SignResult.Refused("declined") }
        assertFailsWith<LifecycleError> {
            CliPresence.proofFor(dir, { "work" }, "vault.change_passphrase", kotlinx.serialization.json.JsonObject(emptyMap()), beforePrompt = { order += "check" })
        }
        assertEquals(listOf("check", "helper"), order)
    }

    @Test
    fun a_failing_preliminary_check_stops_before_the_helper() {
        writeConfig("destructive")
        presence.mustNotBeCalled()
        val e =
            assertFailsWith<AEADBadTagException> {
                CliPresence.proofFor(dir, { "work" }, "vault.change_passphrase", kotlinx.serialization.json.JsonObject(emptyMap()), beforePrompt = { throw AEADBadTagException("bad") })
            }
        assertEquals("bad", e.message)
    }

    @Test
    fun the_help_text_separates_terminal_input_from_an_os_presence_prompt() {
        assertEquals(0, run("vault", "change-passphrase", "--help"))
        val help = out.toString(Charsets.UTF_8).replace(Regex("\\s+"), " ")
        assertTrue("never prompts for a passphrase on the terminal" in help, help)
        assertTrue("OS presence prompt can still appear" in help, help)
    }

    @Test
    fun the_missing_flags_message_separates_terminal_input_from_an_os_presence_prompt() {
        writeConfig("destructive")
        initVault()
        presence.mustNotBeCalled()
        assertEquals(1, run("vault", "change-passphrase", "--json", "--passphrase-stdin", stdin = "$pass\n"))
        val text = out.toString(Charsets.UTF_8)
        assertTrue("invalid_request" in text, text)
        assertTrue("never reads a passphrase from the terminal" in text && "presence proof can still start an OS prompt" in text, text)
    }
}
