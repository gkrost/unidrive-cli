package org.krost.unidrive.auth

import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1016: [CredentialStore.migrate] and [CredentialFileMigration] rewrite a credential file under the
 * policy in force without parsing it, atomically, and a failed rewrite leaves the old file intact. Temp dirs only.
 */
class CredentialFileMigrationTest {
    private lateinit var dir: Path
    private var key: CredentialSealKey? = null
    private val file: Path get() = dir.resolve("token.json")
    private val body = """{"accessToken":"a-secret","refreshToken":"r-secret"}"""

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("credential-file-migration")
        key = null
    }

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun keyed(inner: CredentialProtector = OwnerOnlyFileProtector) = KeyedCredentialProtector(inner) { CredentialSeal.Snapshot(key) }

    private fun migrate(protector: CredentialProtector) = CredentialFileMigration.migrate(dir, listOf("token.json"), protector)

    @Test
    fun `migrate seals a platform-only file when sealing is on`() {
        Files.writeString(file, body)
        key = CredentialSealKey(ByteArray(32) { 1 }, enabled = true)
        assertEquals(1, migrate(keyed()).rewritten)
        assertTrue(KeyedCredentialProtector.isSealed(file))
        assertFalse(Files.readString(file).contains("a-secret"))
    }

    @Test
    fun `migrate rewrites a sealed file platform-only when sealing is off`() {
        Files.writeString(file, body)
        key = CredentialSealKey(ByteArray(32) { 1 }, enabled = true)
        migrate(keyed())
        key = CredentialSealKey(ByteArray(32) { 1 }, enabled = false)
        assertEquals(1, migrate(keyed()).rewritten)
        assertFalse(KeyedCredentialProtector.isSealed(file))
        assertEquals(body, Files.readString(file))
    }

    @Test
    fun `migrate leaves a file that already follows the policy untouched`() {
        Files.writeString(file, body)
        key = CredentialSealKey(ByteArray(32) { 1 }, enabled = true)
        migrate(keyed())
        val before = Files.readAllBytes(file)
        val result = migrate(keyed())
        assertEquals(0, result.rewritten)
        assertTrue(result.complete)
        assertTrue(before.contentEquals(Files.readAllBytes(file)), "a sealed file is not re-sealed under a fresh IV")
    }

    @Test
    fun `a failed rewrite leaves the old file byte-identical and is reported failed`() {
        Files.writeString(file, body)
        key = CredentialSealKey(ByteArray(32) { 1 }, enabled = true)
        val failing =
            object : CredentialProtector {
                override fun protect(id: String, plaintext: String): String = throw CredentialProtectionException("store unavailable")

                override fun decode(id: String, stored: String) = CredentialData(stored, true)

                override fun delete(id: String) = Unit
            }
        val before = Files.readAllBytes(file)
        val result = migrate(KeyedCredentialProtector(failing) { CredentialSeal.Snapshot(key) })
        assertEquals(listOf("token.json"), result.failed)
        assertTrue(before.contentEquals(Files.readAllBytes(file)))
        assertEquals(listOf("token.json"), Files.list(dir).use { it.map { p -> p.fileName.toString() }.toList() }, "no temp file is left behind")
    }

    @Test
    fun `a sealed file without the key is reported locked and left intact`() {
        Files.writeString(file, body)
        key = CredentialSealKey(ByteArray(32) { 1 }, enabled = true)
        migrate(keyed())
        val before = Files.readAllBytes(file)
        key = null
        val result = migrate(keyed())
        assertEquals(listOf("token.json"), result.locked)
        assertTrue(before.contentEquals(Files.readAllBytes(file)))
    }

    @Test
    fun `a file that is absent is not an error`() {
        key = CredentialSealKey(ByteArray(32) { 1 }, enabled = true)
        val result = migrate(keyed())
        assertEquals(0, result.rewritten)
        assertTrue(result.complete)
    }
}
