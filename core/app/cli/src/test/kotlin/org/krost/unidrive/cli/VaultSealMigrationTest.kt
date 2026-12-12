package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.KeyedCredentialProtector
import org.krost.unidrive.sync.Vault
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1016: `vault seal-credentials on|off` rewrites every configured profile's credential files and
 * config.toml's secret fields in the same command, and reports per profile what is true. One test per invariant. Temp
 * config dirs only; the profiles are OneDrive ones whose token file is an owner-only file on Linux (no platform store),
 * nothing is started and no vault outside the temp dir is opened.
 */
class VaultSealMigrationTest {
    private lateinit var dir: Path
    private val originalIn: java.io.InputStream = System.`in`
    private val pass = "seal-migrate-pass-123"
    private val accessSecret = "ACCESS-TOKEN-SECRET-aaa111"
    private val refreshSecret = "REFRESH-TOKEN-SECRET-bbb222"
    private val clientSecret = "CLIENT-SECRET-ccc333"

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("unidrive-seal-migrate-")
        CredentialSeal.clear()
        Vault(dir.resolve("vault.enc")).init(pass.toCharArray())
        Files.writeString(
            dir.resolve("config.toml"),
            """
            [general]

            [providers.one]
            type = "onedrive"
            mode = "mirror"
            sync_root = "${toml(dir.resolve("sync-one"))}"
            client_id = "app-one"
            client_secret = "$clientSecret"

            [providers.two]
            type = "onedrive"
            mode = "mirror"
            sync_root = "${toml(dir.resolve("sync-two"))}"
            client_id = "app-two"
            """.trimIndent(),
        )
        for (name in listOf("one", "two")) writeToken(name)
    }

    @AfterTest
    fun tearDown() {
        System.setIn(originalIn)
        CredentialSeal.clear()
        dir.toFile().deleteRecursively()
    }

    private fun writeToken(
        profile: String,
        file: String = "token.json",
    ) {
        val profileDir = Files.createDirectories(dir.resolve(profile))
        Files.writeString(profileDir.resolve(file), """{"accessToken":"$accessSecret","refreshToken":"$refreshSecret"}""")
    }

    private fun toml(p: Path) = p.toString().replace('\\', '/')

    private fun sealed(
        profile: String,
        file: String = "token.json",
    ) = KeyedCredentialProtector.isSealed(dir.resolve(profile).resolve(file))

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

    private fun sealJson(state: String): JsonObject {
        val (code, out, _) = runCapturing("vault", "seal-credentials", state, "--passphrase-stdin", "--json")
        assertEquals(0, code, out)
        return Json.parseToJsonElement(out.trim()).jsonObject
    }

    private fun JsonObject.profile(name: String): JsonObject =
        getValue("profiles").jsonArray.map { it.jsonObject }.single { it.getValue("name").jsonPrimitive.content == name }

    @Test
    fun `seal on seals a stopped profile's token file in the same command and says migrated`() {
        val json = sealJson("on")
        assertTrue(sealed("one") && sealed("two"), "both token files carry the seal marker right after the command")
        assertEquals("migrated", json.profile("one").getValue("files").jsonPrimitive.content)
        assertEquals("migrated", json.profile("two").getValue("files").jsonPrimitive.content)
    }

    @Test
    fun `seal off rewrites the sealed token file platform-only in the same command and says migrated`() {
        sealJson("on")
        assertTrue(sealed("one"))
        val json = sealJson("off")
        assertFalse(sealed("one") || sealed("two"), "no token file is sealed after off")
        assertEquals("migrated", json.profile("one").getValue("files").jsonPrimitive.content)
    }

    /** Sealing is on, and the marker beside the vault is a non-empty directory, so no remove can succeed (#1386). */
    private fun stickMarker(): Path {
        val marker = dir.resolve("vault.enc.sealing")
        Files.deleteIfExists(marker)
        Files.createDirectory(marker)
        Files.writeString(marker.resolve("occupant"), "x")
        return marker
    }

    @Test
    fun `seal off whose stale marker cannot be removed is a committed write and reports the marker as a warning`() {
        sealJson("on")
        assertTrue(sealed("one"))
        val marker = stickMarker()
        val (code, out, err) = runCapturing("vault", "seal-credentials", "off", "--passphrase-stdin", "--json")
        assertEquals(0, code, "the vault moved, so the write is committed and not a failure; reply $out ${err.take(200)}")
        val reply = Json.parseToJsonElement(out.trim()).jsonObject
        assertTrue(reply.getValue("ok").jsonPrimitive.boolean, out)
        assertEquals("off", reply.getValue("sealing").jsonPrimitive.content)
        assertFalse(reply["warnings"]?.jsonArray.isNullOrEmpty(), "the stale marker is reported, as change-passphrase reports it: $out")
        assertFalse(sealed("one"), "the credential files are rewritten platform-only by the same command")
        assertEquals("migrated", reply.getValue("config_secrets").jsonPrimitive.content, "config.toml is migrated in the same command: $out")
        assertEquals("false", vaultSeal()?.get("enabled"), "the vault itself says sealing off: the write committed")
        assertTrue(Files.isDirectory(marker), "the stale marker over-locks until the next read repairs it")
    }

    @Test
    fun `seal off with an unremovable marker prints the report and the warning and exits 0`() {
        sealJson("on")
        stickMarker()
        val (code, out, err) = runCapturing("vault", "seal-credentials", "off", "--passphrase-stdin")
        assertEquals(0, code, "stdout $out stderr ${err.take(200)}")
        assertTrue("Credential sealing is off" in out, out)
        assertTrue(out.contains("Profile one: files migrated") && out.contains("Profile two: files migrated"), "the per-profile lines follow: $out")
        assertTrue(err.contains("Warning") && err.contains("sealing marker"), err)
        assertFalse(out.contains("Warning"), "the warning goes to stderr, the report alone to stdout: $out")
        assertFalse(sealed("one") || sealed("two"), "the credential files are rewritten platform-only by the same command")
    }

    @Test
    fun `seal on and off with a removable marker report no warning`() {
        val on = sealJson("on")
        val off = sealJson("off")
        assertNull(on["warnings"], on.toString())
        assertNull(off["warnings"], off.toString())
    }

    /** The seal section of the vault as it is on disk, or null when the vault has none. */
    private fun vaultSeal(): Map<String, String>? = Vault(dir.resolve("vault.enc")).read(pass.toCharArray())[CREDENTIAL_SEAL_SECTION]

    /**
     * The vault's commit lock is a non-empty directory, so every vault write fails before the replace (the old vault
     * stands); a read does not need the lock. The marker's own create failure is pinned in `VaultTest` (a read of a
     * sealing-off vault removes whatever stands at the marker's name, so this level cannot plant one).
     */
    private fun blockVaultWrites() {
        val lock = dir.resolve("vault.enc.lock")
        Files.deleteIfExists(lock)
        Files.createDirectory(lock)
        Files.writeString(lock.resolve("occupant"), "x")
    }

    @Test
    fun `seal on whose vault write fails is a failure that seals no file under the uncommitted key`() {
        blockVaultWrites()
        for (extra in listOf(arrayOf("--json"), emptyArray())) {
            val (code, out, err) = runCapturing("vault", "seal-credentials", "on", "--passphrase-stdin", *extra)
            assertEquals(1, code, "${extra.toList()}: stdout $out stderr ${err.take(200)}")
            assertFalse(out.contains("\"ok\":true") || out.contains("Credential sealing is on"), "no success is reported: $out")
            assertTrue(vaultSeal()?.get("enabled") != "true", "${extra.toList()}: the old vault stands, sealing off")
            assertFalse(Files.exists(dir.resolve("vault.enc.sealing")), "${extra.toList()}: no marker appeared")
            assertFalse(sealed("one") || sealed("two"), "${extra.toList()}: no file is sealed under a key the vault does not hold")
        }
    }

    @Test
    fun `seal off whose vault write fails is a failure that keeps sealing on and every file sealed`() {
        sealJson("on")
        blockVaultWrites()
        for (extra in listOf(arrayOf("--json"), emptyArray())) {
            val (code, out, err) = runCapturing("vault", "seal-credentials", "off", "--passphrase-stdin", *extra)
            assertEquals(1, code, "${extra.toList()}: stdout $out stderr ${err.take(200)}")
            assertFalse(out.contains("\"ok\":true") || out.contains("Credential sealing is off"), "no success is reported: $out")
            assertEquals("true", vaultSeal()?.get("enabled"), "${extra.toList()}: the old vault stands, sealing on")
            assertTrue(Files.isRegularFile(dir.resolve("vault.enc.sealing")), "${extra.toList()}: the marker stays with it")
            assertTrue(sealed("one") && sealed("two"), "${extra.toList()}: the migration did not run, every file stays sealed")
        }
    }

    @Test
    fun `seal on seals the pending sign-in file of a profile too`() {
        writeToken("one", "device-flow.json")
        sealJson("on")
        assertTrue(sealed("one", "device-flow.json"))
    }

    @Test
    fun `seal on and off report the config secrets as migrated and rewrite the fields in config toml`() {
        val on = sealJson("on")
        assertEquals("migrated", on.getValue("config_secrets").jsonPrimitive.content)
        assertTrue(Files.readString(dir.resolve("config.toml")).contains(KeyedCredentialProtector.PREFIX), "client_secret is sealed in config.toml")
        val off = sealJson("off")
        assertEquals("migrated", off.getValue("config_secrets").jsonPrimitive.content)
        assertFalse(Files.readString(dir.resolve("config.toml")).contains(KeyedCredentialProtector.PREFIX), "no sealed field is left in config.toml after off")
    }

    @Test
    fun `the human output names every profile with its state`() {
        val (code, out, _) = runCapturing("vault", "seal-credentials", "on", "--passphrase-stdin")
        assertEquals(0, code)
        assertTrue(out.contains("Profile one: files migrated") && out.contains("Profile two: files migrated"), out)
        assertTrue(out.contains("config.toml secret fields: migrated"), out)
    }

    @Test
    fun `no credential and no passphrase appears in the human or the json output of either state`() {
        val secrets = listOf(accessSecret, refreshSecret, clientSecret, pass)
        for (state in listOf("on", "off", "on")) {
            for (extra in listOf(emptyArray<String>(), arrayOf("--json"))) {
                val (_, out, err) = runCapturing("vault", "seal-credentials", state, "--passphrase-stdin", *extra)
                for (secret in secrets) {
                    assertFalse(out.contains(secret) || err.contains(secret), "$state ${extra.toList()}: output carries a secret")
                }
            }
        }
    }

    @Test
    fun `a wrong passphrase touches no credential file`() {
        val (code, out, _) = runCapturing("vault", "seal-credentials", "on", "--passphrase-stdin", "--json", stdin = "wrong-passphrase-xyz\n")
        assertEquals(1, code)
        assertTrue(out.contains("vault_bad_passphrase"), out)
        assertFalse(sealed("one") || sealed("two"))
    }
}
