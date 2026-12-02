package org.krost.unidrive.auth

import kotlinx.serialization.Serializable
import org.junit.Assume.assumeTrue
import org.krost.unidrive.testing.FakeKeychainProtector
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#1182: a replaced platform entry is removed reliably, retried until it is gone. */
class CredentialStoreSupersededTest {
    @Serializable
    data class Sample(
        val accessToken: String,
    )

    private lateinit var dir: Path
    private val protector = FakeKeychainProtector()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-credstore-superseded")
    }

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private fun store() = CredentialStore(dir, "credentials.json", Sample.serializer(), protector = protector)

    private fun liveRevision(): String =
        java.nio.file.Files
            .readString(dir.resolve("credentials.json"))
            .removePrefix(FakeKeychainProtector.PREFIX)

    @Test
    fun `a failed removal keeps the stale entry and the next write removes it`() {
        val store = store()
        store.save(Sample("one"))
        protector.failDiscards = 1
        store.save(Sample("two"))
        assertEquals(2, protector.items.size)

        store.save(Sample("three"))

        assertEquals(setOf(liveRevision()), protector.items.keys)
        assertEquals(Sample("three"), store.load())
    }

    @Test
    fun `a failed removal keeps the stale entry and the next start removes it`() {
        store().save(Sample("one"))
        protector.failDiscards = 1
        store().save(Sample("two"))
        assertEquals(2, protector.items.size)

        val restarted = store()
        assertEquals(Sample("two"), restarted.load())

        assertEquals(setOf(liveRevision()), protector.items.keys)
    }

    @Test
    fun `a store whose removals always fail does not block the write of the new credential`() {
        val store = store()
        protector.failDiscards = Int.MAX_VALUE
        store.save(Sample("one"))
        store.save(Sample("two"))
        store.save(Sample("three"))

        assertEquals(Sample("three"), store.load())
        assertEquals(3, protector.items.size)
        assertTrue(liveRevision() in protector.items)

        protector.failDiscards = 0
        store.save(Sample("four"))
        assertEquals(setOf(liveRevision()), protector.items.keys)
    }

    @Test
    fun `the live entry is never removed by a retry`() {
        val store = store()
        store.save(Sample("one"))
        protector.failDiscards = 1
        store.save(Sample("two"))
        val live = liveRevision()

        repeat(3) { assertEquals(Sample("two"), store().load()) }

        assertTrue(live in protector.items)
        assertEquals(setOf(live), protector.items.keys)
    }

    /** A keychain whose entry is bound to one id: a discard under another id finds nothing (success), under [failId] throws while [failing]. */
    private class IdBoundKeychain(
        private val owner: String,
    ) : CredentialProtector {
        val items = mutableMapOf<String, String>()
        var failing = false

        override fun protect(id: String, plaintext: String): String {
            val revision = java.util.UUID.randomUUID().toString()
            items[revision] = plaintext
            return FakeKeychainProtector.PREFIX + revision
        }

        override fun decode(id: String, stored: String): CredentialData =
            CredentialData(items[stored.removePrefix(FakeKeychainProtector.PREFIX)] ?: throw CredentialProtectionException("none"), true)

        override fun delete(id: String) = Unit

        override fun discard(id: String, reference: String) {
            if (id != owner) return
            if (failing) throw CredentialProtectionException("transient (test)")
            items.remove(reference.removePrefix(FakeKeychainProtector.PREFIX))
        }
    }

    @Test
    fun `an absent entry under one id does not settle a transient failure under the other id`() {
        assumeTrue(
            "OwnerOnly refuses to restrict a link or junction on Windows and CredentialStore.saveSerialized requires " +
                "the dir it is given owner-only, so a store behind a symlink cannot be written there",
            !System.getProperty("os.name").lowercase().contains("win"),
        )
        val real = java.nio.file.Files.createDirectories(dir.resolve("real"))
        val link = java.nio.file.Files.createSymbolicLink(dir.resolve("link"), real)
        val keychain = IdBoundKeychain(owner = real.toRealPath().resolve("credentials.json").toString())
        fun linked() = CredentialStore(link, "credentials.json", Sample.serializer(), protector = keychain)
        linked().save(Sample("one"))
        keychain.failing = true
        linked().save(Sample("two"))
        assertEquals(2, keychain.items.size)

        keychain.failing = false
        linked().save(Sample("three"))

        assertEquals(1, keychain.items.size)
        assertEquals(Sample("three"), linked().load())
    }
}
