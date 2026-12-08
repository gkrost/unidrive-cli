package org.krost.unidrive.cli

import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.testing.TestScratch
import java.io.IOException
import java.nio.file.Path
import javax.crypto.AEADBadTagException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1322: both passphrases of `vault change-passphrase` are zeroed once the re-key answered —
 * on the success path and on every failure path, in both forms. The doubles are the read lambdas: they hand the
 * cores arrays the test keeps references to, and the assertions answer whether the cores zeroed them after use
 * (the JSON form's writes fail through [Vault]'s `beforeCommit` seam). If these tests are removed or loosened, a
 * re-key leaves the current and the new passphrase in the heap for the rest of the process.
 */
class VaultChangePassphraseZeroingTest {
    private lateinit var dir: Path
    private lateinit var vaultPath: Path
    private val oldPass = "old-pass-123".toCharArray()
    private val newPass = "new-pass-4567".toCharArray()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("vault-rekey-zero")
        vaultPath = dir.resolve("vault.enc")
        Vault(vaultPath).init("old-pass-123".toCharArray())
    }

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `the console form zeroes both passphrases after the re-key committed`() {
        assertEquals(0, vaultChangePassphraseConsole(Vault(vaultPath), dir, { "work" }, { oldPass }, { newPass }))

        Vault(vaultPath).read("new-pass-4567".toCharArray())
        assertFailsWith<AEADBadTagException> { Vault(vaultPath).read("old-pass-123".toCharArray()) }
        assertTrue(oldPass.all { it == '\u0000' }, "the current passphrase is zeroed after the write")
        assertTrue(newPass.all { it == '\u0000' }, "the new passphrase is zeroed after the write")
    }

    @Test
    fun `the console form zeroes both passphrases when the re-key write fails`() {
        val failing = Vault(vaultPath, beforeCommit = { throw IOException("disk full") })

        assertFailsWith<IOException> {
            vaultChangePassphraseConsole(failing, dir, { "work" }, { oldPass }, { newPass })
        }

        Vault(vaultPath).read("old-pass-123".toCharArray())
        assertTrue(oldPass.all { it == '\u0000' }, "the current passphrase is zeroed even when the write throws")
        assertTrue(newPass.all { it == '\u0000' }, "the new passphrase is zeroed even when the write throws")
    }

    @Test
    fun `the json form zeroes both passphrases after the re-key committed`() {
        val json = vaultChangePassphraseJsonCore(Vault(vaultPath), dir, { "work" }, { oldPass }, { newPass })

        assertEquals(true, json["ok"]?.jsonPrimitive?.content?.toBooleanStrictOrNull(), json.toString())
        Vault(vaultPath).read("new-pass-4567".toCharArray())
        assertFailsWith<AEADBadTagException> { Vault(vaultPath).read("old-pass-123".toCharArray()) }
        assertTrue(oldPass.all { it == '\u0000' }, "the current passphrase is zeroed after the write")
        assertTrue(newPass.all { it == '\u0000' }, "the new passphrase is zeroed after the write")
    }

    @Test
    fun `the json form zeroes both passphrases when the re-key write fails`() {
        val failing = Vault(vaultPath, beforeCommit = { throw IOException("disk full") })

        assertFailsWith<IOException> {
            vaultChangePassphraseJsonCore(failing, dir, { "work" }, { oldPass }, { newPass })
        }

        Vault(vaultPath).read("old-pass-123".toCharArray())
        assertTrue(oldPass.all { it == '\u0000' }, "the current passphrase is zeroed even when the write throws")
        assertTrue(newPass.all { it == '\u0000' }, "the new passphrase is zeroed even when the write throws")
    }
}
