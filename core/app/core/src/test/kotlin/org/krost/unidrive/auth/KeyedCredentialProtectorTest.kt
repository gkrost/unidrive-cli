package org.krost.unidrive.auth

import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import org.krost.unidrive.testing.FakePlatformProtector
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#797 (P3): the keyed seal over the platform protector. One test per invariant:
 * the platform layer alone recovers only ciphertext; a missing or wrong key is a [CredentialProtectionException]
 * naming the file, never "signed out"; migration runs in both directions, survives a crash mid-way, and a locked
 * process never rewrites a sealed file as platform-only.
 */
class KeyedCredentialProtectorTest {
    @Serializable
    data class Creds(
        val jwt: String,
        val mnemonic: String,
    )

    private lateinit var dir: Path
    private val platform = FakePlatformProtector()
    private var current: CredentialSealKey? = null
    private val secret = CredentialSealKey.generateSecret()
    private val value = Creds(jwt = "jwt-value", mnemonic = "synthetic mnemonic words for the seal test")

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("keyed-protector-test")
        CredentialSeal.clear()
    }

    @AfterTest
    fun tearDown() {
        CredentialSeal.clear()
        dir.toFile().deleteRecursively()
    }

    private fun keyed(): KeyedCredentialProtector = KeyedCredentialProtector(platform) { CredentialSeal.Snapshot(current) }

    private fun store(protector: CredentialProtector? = keyed()): CredentialStore<Creds> =
        CredentialStore(dir, "credentials.json", serializer<Creds>(), protector = protector)

    private val file: Path get() = dir.resolve("credentials.json")

    private fun onDisk(): String = Files.readString(file)

    private fun unlock(enabled: Boolean = true) {
        current = CredentialSealKey(secret, enabled)
    }

    @Test
    fun `a sealed file cannot be recovered with the platform protector alone`() {
        unlock()
        store().save(value)
        assertTrue(onDisk().startsWith(KeyedCredentialProtector.PREFIX), "the on-disk marker is the keyed one: ${onDisk().take(24)}")
        val platformOnly = platform.decode(file.toRealPath().toString(), onDisk()).plaintext
        assertFalse(platformOnly.contains(value.mnemonic), "the platform layer alone must not yield the mnemonic")
        val e = assertFailsWith<CredentialProtectionException> { store(platform).load() }
        assertTrue(e.message!!.contains("credentials.json"), "the refusal names the file: ${e.message}")
    }

    @Test
    fun `a sealed file without the vault key is a protection error naming the file, not signed out`() {
        unlock()
        store().save(value)
        current = null
        val e = assertFailsWith<CredentialProtectionException> { store().load() }
        assertTrue(e.message!!.contains("credentials.json"), "the refusal names the file: ${e.message}")
        assertTrue(e.message!!.contains("vault.unlock"), "the refusal says how to unlock: ${e.message}")
    }

    @Test
    fun `a sealed file under a wrong key is refused naming the file`() {
        unlock()
        store().save(value)
        current = CredentialSealKey(CredentialSealKey.generateSecret(), enabled = true)
        val e = assertFailsWith<CredentialProtectionException> { store().load() }
        assertTrue(e.message!!.contains("credentials.json"), "the refusal names the file: ${e.message}")
        assertTrue(onDisk().startsWith(KeyedCredentialProtector.PREFIX), "a wrong key never rewrites the file")
    }

    @Test
    fun `an unlocked load reads back what was sealed`() {
        unlock()
        store().save(value)
        assertEquals(value, store().load())
    }

    @Test
    fun `a platform-only file is re-sealed on the first unlocked load`() {
        store(platform).save(value)
        assertTrue(onDisk().startsWith(FakePlatformProtector.PREFIX))
        unlock()
        assertEquals(value, store().load())
        assertTrue(onDisk().startsWith(KeyedCredentialProtector.PREFIX), "migrated up: ${onDisk().take(24)}")
        assertEquals(value, store().load(), "the re-sealed file reads back")
        assertNoResidue()
    }

    @Test
    fun `a plaintext legacy file is sealed on the first unlocked load`() {
        Files.writeString(file, """{"jwt":"jwt-value","mnemonic":"${value.mnemonic}"}""")
        unlock()
        assertEquals(value, store().load())
        assertTrue(onDisk().startsWith(KeyedCredentialProtector.PREFIX))
        assertFalse(onDisk().contains(value.mnemonic))
        assertEquals(value, store().load(), "the sealed file reads back")
    }

    @Test
    fun `turning sealing off rewrites the file platform-only on the next unlocked load`() {
        unlock()
        store().save(value)
        unlock(enabled = false)
        assertEquals(value, store().load())
        assertTrue(onDisk().startsWith(FakePlatformProtector.PREFIX), "migrated down: ${onDisk().take(24)}")
        assertEquals(value, store(platform).load(), "the platform protector alone reads it again")
        assertNoResidue()
    }

    @Test
    fun `a crash during migration keeps the old file and the next unlocked load finishes it`() {
        store(platform).save(value)
        val before = onDisk()
        unlock()
        platform.failProtects = 1
        assertFailsWith<CredentialProtectionException> { store().load() }
        assertEquals(before, onDisk(), "the interrupted migration left the old file untouched")
        assertNoResidue()
        assertEquals(value, store().load())
        assertTrue(onDisk().startsWith(KeyedCredentialProtector.PREFIX), "the retry sealed it")
        assertEquals(value, store().load(), "the re-sealed file reads back")
    }

    @Test
    fun `a locked process does not rewrite a sealed file platform-only`() {
        unlock()
        store().save(value)
        val sealed = onDisk()
        current = null
        assertFailsWith<CredentialProtectionException> { store().save(value.copy(jwt = "refreshed")) }
        assertEquals(sealed, onDisk(), "the sealed file is unchanged")
    }

    @Test
    fun `a replacing save over a sealed file succeeds without the key and a plain save stays refused`() {
        unlock()
        store().save(value)
        current = null
        assertFailsWith<CredentialProtectionException> { store().save(value) }
        val fresh = value.copy(jwt = "fresh")
        store().saveReplacingSealed(fresh)
        assertTrue(onDisk().startsWith(FakePlatformProtector.PREFIX), "written with the platform protection only")
        assertEquals(fresh, store().load())
        assertNoResidue()
    }

    @Test
    fun `a replacing save with the key on seals as a plain save does`() {
        unlock()
        store().saveReplacingSealed(value)
        assertTrue(onDisk().startsWith(KeyedCredentialProtector.PREFIX))
        assertEquals(value, store().load())
    }

    /** Records what reaches the platform layer, so a refusal is proven by an untouched inner store. */
    private class RecordingInner : CredentialProtector {
        val writes = mutableListOf<String>()

        override fun protect(id: String, plaintext: String): String {
            writes += id
            return "platform:$plaintext"
        }

        override fun decode(id: String, stored: String) = CredentialData(stored.removePrefix("platform:"), true)

        override fun delete(id: String) = Unit
    }

    @Test
    fun `protect decides the write from one snapshot read`() {
        // The process-wide state is locked and the writer's one read says unlocked: a decision made from one
        // snapshot proceeds on what it read, so a lock published mid-write never surfaces half-applied. The
        // global state stands opposite the seam on purpose — an implementation that takes the key from one read
        // and the policy from a second, separate read sees the opposite answer and must fail (issue#1326).
        CredentialSeal.publish(null, keyRequired = true)
        var reads = 0
        val protector =
            KeyedCredentialProtector(platform) {
                reads++
                if (reads == 1) CredentialSeal.Snapshot(null, keyRequired = false) else CredentialSeal.Snapshot(null, keyRequired = true)
            }
        val store = CredentialStore(dir, "credentials.json", serializer<Creds>(), protector = protector)

        store.save(value)

        assertEquals(1, reads, "the write consulted the key-and-policy snapshot exactly once")
        assertTrue(onDisk().startsWith(FakePlatformProtector.PREFIX), "the write decided by the snapshot it read")
    }

    @Test
    fun `a replacing save decides the write from one snapshot read`() {
        CredentialSeal.publish(null, keyRequired = true)
        var reads = 0
        val protector =
            KeyedCredentialProtector(platform) {
                reads++
                if (reads == 1) CredentialSeal.Snapshot(null, keyRequired = false) else CredentialSeal.Snapshot(null, keyRequired = true)
            }
        val store = CredentialStore(dir, "credentials.json", serializer<Creds>(), protector = protector)

        store.saveReplacingSealed(value)

        assertEquals(1, reads, "the replacement consulted the key-and-policy snapshot exactly once")
        assertTrue(onDisk().startsWith(FakePlatformProtector.PREFIX), "the write decided by the snapshot it read")
    }

    @Test
    fun `a replacing save is refused while sealing is locked, and the platform store is never written`() {
        // The default seam: the writer decides from the process-wide seal state, as a daemon's sign-in does.
        val inner = RecordingInner()
        val store = CredentialStore(dir, "credentials.json", serializer<Creds>(), protector = KeyedCredentialProtector(inner))
        CredentialSeal.install(CredentialSealKey(secret, enabled = true))
        store.saveReplacingSealed(value)
        assertTrue(onDisk().startsWith(KeyedCredentialProtector.PREFIX))
        val writesBeforeLock = inner.writes.size

        // vault.lock on the already-running daemon: the key is gone, sealing stays on (issue#1326). The state
        // arrives as one publish; the real transition is exercised by the cli lock test on dropVaultData.
        CredentialSeal.publish(key = null, keyRequired = true)

        val e = assertFailsWith<CredentialLockedException> { store.saveReplacingSealed(value.copy(jwt = "signed-in-again")) }
        assertTrue(e.message!!.contains("credentials.json"), "the refusal names the file: ${e.message}")
        assertTrue(e.message!!.contains("vault.unlock"), "the refusal says how to unlock: ${e.message}")
        assertTrue(onDisk().startsWith(KeyedCredentialProtector.PREFIX), "the sealed file was not downgraded")
        assertEquals(writesBeforeLock, inner.writes.size, "the inner platform store was never asked while locked")

        // A fresh entry has no sealed file to guard it: the locked policy alone must refuse the replacement save.
        val fresh = CredentialStore(dir, "fresh.json", serializer<Creds>(), protector = KeyedCredentialProtector(RecordingInner()))
        assertFailsWith<CredentialLockedException> { fresh.saveReplacingSealed(value) }
        assertFalse(Files.exists(dir.resolve("fresh.json")))
    }

    @Test
    fun `without a vault key and no sealed file the platform protection is unchanged`() {
        store().save(value)
        assertTrue(onDisk().startsWith(FakePlatformProtector.PREFIX))
        assertEquals(value, store().load())
        assertTrue(onDisk().startsWith(FakePlatformProtector.PREFIX), "no migration without a key")
    }

    @Test
    fun `lock after unlock refuses the read again`() {
        unlock()
        store().save(value)
        assertEquals(value, store().load())
        current = null
        assertFailsWith<CredentialProtectionException> { store().load() }
    }

    private fun assertNoResidue() {
        val names = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() }
        assertEquals(listOf("credentials.json"), names, "no temp or backup copy left behind")
    }

    @Test
    fun `the data key of a fixed secret is the pinned one`() {
        // The on-disk format (unidrive-keyed-v1) bakes the KDF in: files sealed today must open under every later
        // version. The vector was derived with an independent HKDF-SHA256 (Python hmac), info unidrive/credential-seal/v1.
        val fixed = ByteArray(CredentialSealKey.SECRET_BYTES) { it.toByte() }
        assertEquals(
            "ee24f0e4bca945d4970ef337a04a641e8ddaa6ffc54b028ff46989705e68de03",
            CredentialSealKey(fixed, enabled = true).dataKey.encoded.joinToString("") { "%02x".format(it) },
        )
    }
}
