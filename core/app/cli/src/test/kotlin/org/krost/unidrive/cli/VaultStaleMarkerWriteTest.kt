package org.krost.unidrive.cli

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.io.VAULT_PASSPHRASE_ENV
import org.krost.unidrive.sync.ConfigSecrets
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.Vault
import org.slf4j.LoggerFactory
import picocli.CommandLine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1386, the owner's "use writeReporting": a vault write that committed but could not remove the stale sealing marker
 * (`vault.enc.sealing`) is a success with a warning in every vault writer, as `change-passphrase` and `seal-credentials`
 * already report it — exit 0 or `ok:true`, the warning on stderr or in `warnings[]`, and the vault on disk holds the
 * new data. A write that really fails (the commit lock is a non-empty directory) still fails and keeps the old vault.
 * The marker is made unremovable as a non-empty directory. Temp config dirs only; every secret is made up.
 */
class VaultStaleMarkerWriteTest {
    private lateinit var dir: Path
    private val originalIn: java.io.InputStream = System.`in`
    private val pass = "stale-marker-pass-123"
    private val clientSecret = "CLIENT-SECRET-stale-111"
    private val vault get() = Vault(dir.resolve("vault.enc"))

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("unidrive-stale-marker-")
        CredentialSeal.clear()
        vault.init(pass.toCharArray())
        writeConfig(withSecret = true)
    }

    @AfterTest
    fun tearDown() {
        System.setIn(originalIn)
        CredentialSeal.clear()
        dir.toFile().deleteRecursively()
    }

    private fun writeConfig(withSecret: Boolean) {
        val secretLine = if (withSecret) "client_secret = \"$clientSecret\"\n" else ""
        Files.writeString(
            dir.resolve("config.toml"),
            "[general]\n\n[providers.one]\ntype = \"onedrive\"\nmode = \"mirror\"\n" +
                "sync_root = \"${dir.resolve("sync-one").toString().replace('\\', '/')}\"\n$secretLine" +
                "\n[providers.work]\ntype = \"internxt\"\n",
        )
    }

    private fun data(): Map<String, Map<String, String>> = vault.read(pass.toCharArray())

    /** The `client_secret` of [profile] in config.toml as the engine reads it: decoded by the host's at-rest protector. */
    private fun restoredClientSecret(profile: String): String? {
        val configPath = dir.resolve("config.toml")
        val raw = SyncConfig.parseRaw(Files.readString(configPath)).providers[profile]
        return ConfigSecrets.decode(raw, profile, configPath)?.client_secret
    }

    /** The marker beside a sealing-off vault is a non-empty directory: no write can remove it. */
    private fun stickMarker() {
        val marker = dir.resolve("vault.enc.sealing")
        Files.createDirectory(marker)
        Files.writeString(marker.resolve("occupant"), "x")
    }

    /** The vault's commit lock is a non-empty directory: every vault write fails before the replace. */
    private fun blockVaultWrites() {
        val lock = dir.resolve("vault.enc.lock")
        Files.deleteIfExists(lock)
        Files.createDirectory(lock)
        Files.writeString(lock.resolve("occupant"), "x")
    }

    private fun runCapturing(
        vararg args: String,
        stdin: String = "$pass\n",
    ): Triple<Int, String, String> {
        System.setIn(ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)))
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val origOut = System.out
        val origErr = System.err
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        try {
            val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
            return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
        } finally {
            System.setOut(origOut)
            System.setErr(origErr)
        }
    }

    /** The `--json` form: exit 0, `ok:true` and a `warnings` entry naming the marker; the reply. */
    private fun okWithWarning(run: Triple<Int, String, String>): JsonObject {
        val (code, out, err) = run
        assertEquals(0, code, "a committed write is not a failure: stdout $out stderr ${err.take(300)}")
        val reply = Json.parseToJsonElement(out.trim()).jsonObject
        assertTrue(reply.getValue("ok").jsonPrimitive.boolean, out)
        val warnings = reply["warnings"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        assertTrue(warnings.any { "sealing marker" in it }, "the stale marker is a warnings entry: $out")
        return reply
    }

    /** The human form: exit 0, the report on stdout, one warning naming the marker on stderr; stdout. */
    private fun humanWithWarning(run: Triple<Int, String, String>): String {
        val (code, out, err) = run
        assertEquals(0, code, "a committed write is not a failure: stdout $out stderr ${err.take(300)}")
        assertTrue(err.lines().any { it.startsWith("Warning:") && "sealing marker" in it }, "the warning goes to stderr: $err")
        assertFalse(out.contains("Warning"), "the report alone goes to stdout: $out")
        return out
    }

    private fun failed(run: Triple<Int, String, String>) {
        val (code, out, err) = run
        assertEquals(1, code, "stdout $out stderr ${err.take(300)}")
        assertFalse(out.contains("\"ok\":true"), "no success is reported: $out")
    }

    // ── init ──

    @Test
    fun `init beside a leftover stale marker installs the vault and answers ok with a warning`() {
        vault.delete()
        stickMarker()
        okWithWarning(runCapturing("vault", "init", "--passphrase-stdin", "--json"))
        assertEquals(emptyMap(), data(), "the new, empty vault is installed")
    }

    @Test
    fun `init beside a leftover stale marker prints the initialized line and warns on stderr`() {
        vault.delete()
        stickMarker()
        assertTrue("Vault initialized" in humanWithWarning(runCapturing("vault", "init", "--passphrase-stdin")))
        assertEquals(emptyMap(), data(), "the new, empty vault is installed")
    }

    @Test
    fun `init whose vault write fails exits 1 and leaves no vault`() {
        vault.delete()
        blockVaultWrites()
        for (extra in listOf(arrayOf("--json"), emptyArray())) {
            failed(runCapturing("vault", "init", "--passphrase-stdin", *extra))
            assertFalse(vault.exists(), "${extra.toList()}: no vault was installed")
        }
    }

    // ── encrypt ──

    @Test
    fun `encrypt with a stale marker moves the secrets and answers ok with a warning`() {
        stickMarker()
        val reply = okWithWarning(runCapturing("vault", "encrypt", "--passphrase-stdin", "--json"))
        assertEquals(1, reply.getValue("profiles").jsonPrimitive.content.toInt())
        assertEquals(clientSecret, data()["one"]?.get("client_secret"), "the vault holds the secret")
        assertFalse(clientSecret in Files.readString(dir.resolve("config.toml")), "config.toml is cut all the same")
    }

    @Test
    fun `encrypt with a stale marker prints the report and warns on stderr`() {
        stickMarker()
        assertTrue("Encrypted credentials for 1 profile(s)." in humanWithWarning(runCapturing("vault", "encrypt", "--passphrase-stdin")))
        assertEquals(clientSecret, data()["one"]?.get("client_secret"), "the vault holds the secret")
        assertFalse(clientSecret in Files.readString(dir.resolve("config.toml")), "config.toml is cut all the same")
    }

    @Test
    fun `encrypt whose vault write fails exits 1 and keeps the secret in config toml only`() {
        blockVaultWrites()
        for (extra in listOf(arrayOf("--json"), emptyArray())) {
            failed(runCapturing("vault", "encrypt", "--passphrase-stdin", *extra))
            assertEquals(emptyMap(), data(), "${extra.toList()}: the old vault stands")
            assertTrue(clientSecret in Files.readString(dir.resolve("config.toml")), "${extra.toList()}: config.toml keeps the secret")
        }
    }

    // ── decrypt ──

    /** A vault holding profile one's secret and an orphan entry, so decrypt rewrites the vault instead of deleting it. */
    private fun vaultForDecrypt() {
        writeConfig(withSecret = false)
        vault.write(pass.toCharArray(), mapOf("one" to mapOf("client_secret" to clientSecret), "gone" to mapOf("password" to "p")))
    }

    @Test
    fun `decrypt with a stale marker restores the profile and answers ok with a warning`() {
        vaultForDecrypt()
        stickMarker()
        val reply = okWithWarning(runCapturing("vault", "decrypt", "--passphrase-stdin", "--json"))
        assertEquals(1, reply.getValue("restored_profiles").jsonPrimitive.content.toInt())
        assertEquals(setOf("gone"), data().keys, "the rewritten vault keeps only the orphan")
        // The restored secret sits in config.toml in the form the host stores secrets in (a DPAPI reference on Windows),
        // so it is read back through the same decode the engine uses, not as plaintext text of the file.
        assertEquals(clientSecret, restoredClientSecret("one"), "config.toml holds the restored secret")
    }

    @Test
    fun `decrypt with a stale marker prints the report and warns on stderr`() {
        vaultForDecrypt()
        stickMarker()
        val (code, out, err) = runCapturing("vault", "decrypt", "--passphrase-stdin")
        assertTrue("Credentials of 1 profile(s) restored" in humanWithWarning(Triple(code, out, err)), out)
        assertTrue(err.contains("vault forget gone"), "the orphan's own warning stays: $err")
        assertEquals(setOf("gone"), data().keys, "the rewritten vault keeps only the orphan")
    }

    // ── forget ──

    private fun vaultWithOrphan() = vault.write(pass.toCharArray(), mapOf("gone" to mapOf("password" to "p"), "keep" to mapOf("password" to "k")))

    @Test
    fun `forget with a stale marker drops the entry and answers ok with a warning`() {
        vaultWithOrphan()
        stickMarker()
        val reply = okWithWarning(runCapturing("vault", "forget", "gone", "--passphrase-stdin", "--json"))
        assertTrue(reply.getValue("removed").jsonPrimitive.boolean)
        assertEquals(setOf("keep"), data().keys)
    }

    @Test
    fun `forget with a stale marker prints the dropped line and warns on stderr`() {
        vaultWithOrphan()
        stickMarker()
        assertTrue("Dropped the vault entry of profile 'gone'." in humanWithWarning(runCapturing("vault", "forget", "gone", "--passphrase-stdin")))
        assertEquals(setOf("keep"), data().keys)
    }

    @Test
    fun `forget whose vault write fails exits 1 and keeps the entry`() {
        vaultWithOrphan()
        blockVaultWrites()
        for (extra in listOf(arrayOf("--json"), emptyArray())) {
            failed(runCapturing("vault", "forget", "gone", "--passphrase-stdin", *extra))
            assertEquals(setOf("gone", "keep"), data().keys, "${extra.toList()}: the old vault stands")
        }
    }

    // ── xtra-set / xtra-clear ──

    private val xtraStdin = "$pass\nxtra-pass-stale-1\n"

    private fun vaultXtra(): String? = data()[XTRA_VAULT_ENTRY]?.get(XTRA_VAULT_FIELD)

    @Test
    fun `xtra-set with a stale marker stores the passphrase and answers ok with a warning`() {
        stickMarker()
        okWithWarning(runCapturing("vault", "xtra-set", "--passphrase-stdin", "--xtra-passphrase-stdin", "--json", stdin = xtraStdin))
        assertEquals("xtra-pass-stale-1", vaultXtra())
    }

    @Test
    fun `xtra-set with a stale marker prints the stored line and warns on stderr`() {
        stickMarker()
        val out = humanWithWarning(runCapturing("vault", "xtra-set", "--passphrase-stdin", "--xtra-passphrase-stdin", stdin = xtraStdin))
        assertTrue("Stored the X-tra passphrase in the vault." in out, out)
        assertEquals("xtra-pass-stale-1", vaultXtra())
    }

    @Test
    fun `xtra-set whose vault write fails exits 1 and stores nothing`() {
        blockVaultWrites()
        for (extra in listOf(arrayOf("--json"), emptyArray())) {
            failed(runCapturing("vault", "xtra-set", "--passphrase-stdin", "--xtra-passphrase-stdin", *extra, stdin = xtraStdin))
            assertNull(vaultXtra(), "${extra.toList()}: the old vault stands")
        }
    }

    @Test
    fun `xtra-clear with a stale marker drops the passphrase and reports success with a warning in both forms`() {
        for (json in listOf(true, false)) {
            // writeReporting: from the second round on, the marker is already stuck.
            vault.writeReporting(pass.toCharArray(), mapOf(XTRA_VAULT_ENTRY to mapOf(XTRA_VAULT_FIELD to "old")))
            if (!Files.exists(dir.resolve("vault.enc.sealing"))) stickMarker()
            val run = runCapturing("vault", "xtra-clear", "--passphrase-stdin", *(if (json) arrayOf("--json") else emptyArray()))
            if (json) {
                assertTrue(okWithWarning(run).getValue("removed").jsonPrimitive.boolean)
            } else {
                assertTrue("Dropped the X-tra passphrase from the vault." in humanWithWarning(run))
            }
            assertNull(vaultXtra(), "json=$json: the vault no longer holds it")
        }
    }

    // ── internxt-password-set / -clear ──

    private val internxtStdin = "$pass\nuser@example.invalid\nix-pw-stale-1\n"

    private fun internxtArgs(
        verb: String,
        json: Boolean,
    ): Array<String> =
        arrayOf("vault", verb, "--profile", "work", "--passphrase-stdin") +
            (if (verb == "internxt-password-set") arrayOf("--email-stdin", "--password-stdin") else emptyArray()) +
            (if (json) arrayOf("--json") else emptyArray())

    @Test
    fun `internxt-password-set with a stale marker stores the password and answers ok with a warning`() {
        stickMarker()
        val reply = okWithWarning(runCapturing(*internxtArgs("internxt-password-set", json = true), stdin = internxtStdin))
        assertTrue(reply.getValue("stored").jsonPrimitive.boolean)
        assertTrue(internxtPasswordSection("work") in data(), "the vault holds the sign-in")
    }

    @Test
    fun `internxt-password-set with a stale marker prints the result and warns on stderr`() {
        stickMarker()
        val out = humanWithWarning(runCapturing(*internxtArgs("internxt-password-set", json = false), stdin = internxtStdin))
        assertTrue("\"stored\":true" in out, out)
        assertTrue(internxtPasswordSection("work") in data(), "the vault holds the sign-in")
    }

    @Test
    fun `internxt-password-clear with a stale marker removes the password and reports success with a warning in both forms`() {
        for (json in listOf(true, false)) {
            // writeReporting: from the second round on, the marker is already stuck.
            vault.writeReporting(pass.toCharArray(), mapOf(internxtPasswordSection("work") to mapOf("email" to "user@example.invalid", "password" to "pw")))
            if (!Files.exists(dir.resolve("vault.enc.sealing"))) stickMarker()
            val run = runCapturing(*internxtArgs("internxt-password-clear", json))
            if (json) {
                assertTrue(okWithWarning(run).getValue("removed").jsonPrimitive.boolean)
            } else {
                assertTrue("\"removed\":true" in humanWithWarning(run))
            }
            assertFalse(internxtPasswordSection("work") in data(), "json=$json: the vault no longer holds it")
        }
    }

    // ── the non-command writers: the X-tra rotation's vault step and the daemon's rewrite ──

    @Test
    fun `the X-tra rotation's vault update with a stale marker succeeds and warns instead of the recovery message`() {
        vault.write(pass.toCharArray(), mapOf(XTRA_VAULT_ENTRY to mapOf(XTRA_VAULT_FIELD to "old-xtra")))
        stickMarker()
        val sources = PassphraseSources(env = { if (it == VAULT_PASSPHRASE_ENV) pass else null }, consolePresent = { false })
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val origOut = System.out
        val origErr = System.err
        val code =
            try {
                System.setOut(PrintStream(out, true, Charsets.UTF_8))
                System.setErr(PrintStream(err, true, Charsets.UTF_8))
                Main().apply { configDir = dir.toString() }.updateVaultXtraAfterChange("new-xtra".toCharArray(), sources)
            } finally {
                System.setOut(origOut)
                System.setErr(origErr)
            }
        humanWithWarning(Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8)))
        assertTrue("Updated the vault's X-tra passphrase." in out.toString(Charsets.UTF_8))
        assertFalse("key file already changed" in err.toString(Charsets.UTF_8), "no recovery message: the entry is updated")
        assertEquals("new-xtra", vaultXtra())
    }

    @Test
    fun `the daemon's vault rewrite with a stale marker answers ok, keeps the new data and logs a warning`() {
        stickMarker()
        val logs = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger("org.krost.unidrive.cli.DaemonVaultStart") as Logger
        val level = logger.level
        logger.level = Level.WARN
        logger.addAppender(logs)
        val main = Main().apply { configDir = dir.toString() }
        try {
            val outcome = main.rewriteDaemonVault(pass.toCharArray()) { it + ("added" to mapOf("k" to "v")) }
            assertIs<VaultUnlockOutcome.Ok>(outcome)
        } finally {
            logger.detachAppender(logs)
            logger.level = level
        }
        assertEquals(mapOf("k" to "v"), data()["added"], "the vault holds the change")
        assertEquals(mapOf("k" to "v"), main.vaultDataCache?.get("added"), "the daemon keeps the new data in memory")
        assertTrue(logs.list.any { it.level == Level.WARN && "sealing marker" in it.formattedMessage }, logs.list.toString())
    }

    @Test
    fun `the daemon's vault rewrite whose write fails is a failure and keeps the old vault`() {
        blockVaultWrites()
        val main = Main().apply { configDir = dir.toString() }
        assertIs<VaultUnlockOutcome.Failed>(main.rewriteDaemonVault(pass.toCharArray()) { it + ("added" to mapOf("k" to "v")) })
        assertEquals(emptyMap(), data(), "the old vault stands")
        assertNull(main.vaultDataCache, "nothing new is kept in memory")
    }
}
