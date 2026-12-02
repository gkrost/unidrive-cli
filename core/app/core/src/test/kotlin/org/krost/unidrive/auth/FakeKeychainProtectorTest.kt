package org.krost.unidrive.auth

import org.krost.unidrive.testing.FakeKeychainProtector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The fake keychain keeps the reference format of the platform stores it stands in for (gkrost/unidrive-cli#1159). */
class FakeKeychainProtectorTest {
    @Test
    fun `a bare revision is not a reference and discards nothing`() {
        val keychain = FakeKeychainProtector()
        val reference = keychain.protect("credentials.json", "secret")
        val revision = reference.removePrefix(FakeKeychainProtector.PREFIX)

        keychain.discard("credentials.json", revision)

        assertEquals("secret", keychain.items[revision], "the entry survives a discard by its bare revision")
        keychain.discard("credentials.json", reference)
        assertFalse(revision in keychain.items, "the full reference removes it")
    }

    @Test
    fun `a discard under another id finds nothing and does not ask the store`() {
        val keychain = FakeKeychainProtector().apply { failDiscards = 1 }
        val reference = keychain.protect("credentials.json", "secret")

        keychain.discard("credentials.json.real", reference)

        assertTrue(keychain.items.containsValue("secret"))
        assertEquals(1, keychain.failDiscards, "a store that was not asked does not fail")
        keychain.failDiscards = 0
        keychain.discard("credentials.json", reference)
        assertTrue(keychain.items.isEmpty(), "the protecting id removes the entry")
    }
}
