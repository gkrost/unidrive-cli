package org.krost.unidrive.cli

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.krost.unidrive.sync.Vault
import picocli.CommandLine

/**
 * The stdin variants of the vault commands (issue#796): `vault init`, `vault encrypt` and
 * `vault change-passphrase` take `--passphrase-stdin` (and `--new-passphrase-stdin`), so a client
 * sets up and re-keys the vault without a console. The passphrase is never an argument.
 */
class VaultStdinTest {
    private lateinit var dir: Path
    private val originalIn: java.io.InputStream = System.`in`

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("unidrive-vault-stdin-")
    }

    @AfterTest
    fun tearDown() {
        System.setIn(originalIn)
        dir.toFile().deleteRecursively()
    }

    private fun run(
        vararg args: String,
        stdin: String = "",
    ): Int {
        System.setIn(ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)))
        return CommandLine(Main()).execute("-c", dir.toString(), *args)
    }

    private val vault get() = Vault(dir.resolve("vault.enc"))

    @Test
    fun `vault init reads the passphrase from standard input with no console`() {
        assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "first-vault-pass\nsecond line stays unread\n"))
        assertTrue(vault.exists())
        // The vault is readable with the piped passphrase (and nothing else was consumed).
        vault.read("first-vault-pass".toCharArray())
    }

    @Test
    fun `vault encrypt reads the passphrase from standard input and moves the config secrets`() {
        assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "encrypt-pass\n"))
        Files.writeString(
            dir.resolve("config.toml"),
            """
            [general]

            [providers.p1]
            type = "s3"
            mode = "mirror"
            bucket = "b"
            region = "r"
            access_key_id = "AKIA-PLAIN"
            secret_access_key = "SECRET-PLAIN"
            """.trimIndent(),
        )
        assertEquals(0, run("vault", "encrypt", "--passphrase-stdin", stdin = "encrypt-pass\n"))
        val config = Files.readString(dir.resolve("config.toml"))
        assertFalse(config.contains("SECRET-PLAIN"), "the secret left config.toml")
        assertFalse(config.contains("AKIA-PLAIN"), "the access key moved too")
        val data = vault.read("encrypt-pass".toCharArray())
        assertEquals("SECRET-PLAIN", data.getValue("p1").getValue("secret_access_key"))
    }

    @Test
    fun `vault change-passphrase reads both passphrases from standard input`() {
        assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "old-pass-123\n"))
        assertEquals(0, run("vault", "change-passphrase", "--passphrase-stdin", "--new-passphrase-stdin", stdin = "old-pass-123\nnew-pass-456\n"))
        vault.read("new-pass-456".toCharArray())
        try {
            vault.read("old-pass-123".toCharArray())
            error("the old passphrase must no longer open the vault")
        } catch (_: javax.crypto.AEADBadTagException) {
            // expected: the vault was re-keyed
        }
    }

    // #1038: a vault write that lands while change-passphrase waits for the new passphrase survives the re-key.
    @Test
    fun `vault change-passphrase keeps a vault write made while it read the new passphrase`() {
        assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "old-pass-123\n"))
        System.setIn(
            WriteBeforeSecondLine("old-pass-123\nnew-pass-456\n") {
                ConfigFileTransaction.withLock(dir.resolve("config.toml")) {
                    vault.write("old-pass-123".toCharArray(), mapOf("written-meanwhile" to mapOf("k" to "v")))
                }
            },
        )
        assertEquals(0, CommandLine(Main()).execute("-c", dir.toString(), "vault", "change-passphrase", "--passphrase-stdin", "--new-passphrase-stdin"))
        assertEquals(mapOf("k" to "v"), vault.read("new-pass-456".toCharArray())["written-meanwhile"])
    }

    // A sealing-off vault whose stale sealing marker cannot be removed: the marker's name is held by a non-empty directory.
    private fun vaultWithUnremovableMarker(pass: String) {
        assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "$pass\n"))
        Files.createDirectory(vault.sealingMarker)
        Files.createFile(vault.sealingMarker.resolve("held"))
    }

    private fun opens(pass: String): Boolean = runCatching { vault.read(pass.toCharArray()) }.isSuccess

    private fun capture(block: () -> Int): Triple<Int, String, String> {
        val out = java.io.ByteArrayOutputStream()
        val err = java.io.ByteArrayOutputStream()
        val (origOut, origErr) = System.out to System.err
        System.setOut(java.io.PrintStream(out, true, "UTF-8"))
        System.setErr(java.io.PrintStream(err, true, "UTF-8"))
        try {
            return Triple(block(), out.toString("UTF-8"), err.toString("UTF-8"))
        } finally {
            System.setOut(origOut)
            System.setErr(origErr)
        }
    }

    @Test
    fun `vault change-passphrase whose marker cleanup fails exits 0 with a warning and only the new passphrase opens the vault`() {
        vaultWithUnremovableMarker("old-pass-123")

        val (code, out, err) =
            capture { run("vault", "change-passphrase", "--passphrase-stdin", "--new-passphrase-stdin", stdin = "old-pass-123\nnew-pass-456\n") }

        assertEquals(0, code, "the reported outcome agrees with the vault: the new passphrase is in effect")
        assertTrue(out.contains("Vault passphrase changed."), out)
        assertTrue(err.contains("Warning:") && err.contains("stale sealing marker"), err)
        assertTrue(opens("new-pass-456"))
        assertFalse(opens("old-pass-123"))
    }

    @Test
    fun `vault change-passphrase --json whose marker cleanup fails answers ok with a warnings entry and only the new passphrase opens the vault`() {
        vaultWithUnremovableMarker("old-pass-123")

        val (code, out, _) =
            capture {
                run("vault", "change-passphrase", "--json", "--passphrase-stdin", "--new-passphrase-stdin", stdin = "old-pass-123\nnew-pass-456\n")
            }

        val reply = kotlinx.serialization.json.Json.parseToJsonElement(out.trim()).let { it as kotlinx.serialization.json.JsonObject }
        assertEquals(0, code)
        assertEquals("true", reply.getValue("ok").toString())
        val warnings = reply.getValue("warnings") as kotlinx.serialization.json.JsonArray
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].toString().contains("stale sealing marker"))
        assertTrue(opens("new-pass-456"))
        assertFalse(opens("old-pass-123"))
    }

    @Test
    fun `vault change-passphrase --json with a working marker answers ok without warnings`() {
        assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "old-pass-123\n"))

        val (code, out, _) =
            capture {
                run("vault", "change-passphrase", "--json", "--passphrase-stdin", "--new-passphrase-stdin", stdin = "old-pass-123\nnew-pass-456\n")
            }

        val reply = kotlinx.serialization.json.Json.parseToJsonElement(out.trim()) as kotlinx.serialization.json.JsonObject
        assertEquals(0, code)
        assertFalse("warnings" in reply, out)
        assertTrue(opens("new-pass-456"))
    }

    @Test
    fun `vault change-passphrase --json with a wrong old passphrase fails and the old passphrase still opens the vault`() {
        vaultWithUnremovableMarker("old-pass-123")

        val (code, out, _) =
            capture {
                run("vault", "change-passphrase", "--json", "--passphrase-stdin", "--new-passphrase-stdin", stdin = "not-the-old-pass\nnew-pass-456\n")
            }

        assertEquals(1, code)
        assertTrue(out.contains("vault_bad_passphrase"), out)
        assertTrue(opens("old-pass-123"))
        assertFalse(opens("new-pass-456"))
    }

    @Test
    fun `vault xtra-set reads both passphrases from standard input and xtra-clear drops the entry`() {
        assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "vault-pass-123\n"))
        assertEquals(
            0,
            run("vault", "xtra-set", "--passphrase-stdin", "--xtra-passphrase-stdin", stdin = "vault-pass-123\nxtra-pass-456\n"),
        )
        assertEquals(
            "xtra-pass-456",
            vault.read("vault-pass-123".toCharArray()).getValue(XTRA_VAULT_ENTRY).getValue(XTRA_VAULT_FIELD),
        )
        assertEquals(0, run("vault", "xtra-clear", "--passphrase-stdin", stdin = "vault-pass-123\n"))
        assertEquals(emptyMap<String, Map<String, String>>(), vault.read("vault-pass-123".toCharArray()))
    }

    @Test
    fun `vault xtra-set refuses a passphrase that opens none of the X-tra key files and stores nothing`() {
        org.krost.unidrive.xtra.XtraKeyManager(dir.resolve("xtra.key")).generate("right-xtra-pass".toCharArray())
        assertEquals(0, run("vault", "init", "--passphrase-stdin", stdin = "vault-pass-123\n"))
        assertEquals(
            1,
            run("vault", "xtra-set", "--passphrase-stdin", "--xtra-passphrase-stdin", stdin = "vault-pass-123\nwrong-xtra-pass\n"),
        )
        assertEquals(emptyMap<String, Map<String, String>>(), vault.read("vault-pass-123".toCharArray()))
        assertEquals(
            0,
            run("vault", "xtra-set", "--passphrase-stdin", "--xtra-passphrase-stdin", stdin = "vault-pass-123\nright-xtra-pass\n"),
        )
        assertEquals(
            "right-xtra-pass",
            vault.read("vault-pass-123".toCharArray()).getValue(XTRA_VAULT_ENTRY).getValue(XTRA_VAULT_FIELD),
        )
    }
}
