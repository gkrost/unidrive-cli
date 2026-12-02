package org.krost.unidrive.testing

import org.krost.unidrive.auth.CredentialData
import org.krost.unidrive.auth.CredentialProtectionException
import org.krost.unidrive.auth.CredentialProtector
import java.util.UUID

/**
 * A stand-in for a reference-keeping platform store (the macOS login Keychain) where the OS store is not available:
 * the secret lives in [items], keyed by revision, and the file holds only `unidrive-keychain-v1:<revision>`, as
 * [org.krost.unidrive.auth.MacKeychainCredentialProtector] does. A test reads [items] to see what the store holds.
 */
class FakeKeychainProtector : CredentialProtector {
    val items = mutableMapOf<String, String>()

    /** The id each revision was protected under: a real store binds its entries, so a discard under another id finds nothing. */
    private val boundIds = mutableMapOf<String, String>()

    /** The next this many [discard] calls fail (a locked store); [Int.MAX_VALUE] makes every one fail. */
    var failDiscards: Int = 0

    override fun protect(id: String, plaintext: String): String {
        val revision = UUID.randomUUID().toString()
        items[revision] = plaintext
        boundIds[revision] = id
        return PREFIX + revision
    }

    override fun decode(id: String, stored: String): CredentialData {
        if (!stored.startsWith(PREFIX)) return CredentialData(stored, false)
        val item = items[stored.removePrefix(PREFIX)] ?: throw CredentialProtectionException("no keychain item (test)")
        return CredentialData(item, true)
    }

    override fun delete(id: String) = items.clear()

    override fun discard(id: String, reference: String) {
        // The platform stores ignore a reference that is not theirs; so does the fake, before it asks the bound ids.
        if (!reference.startsWith(PREFIX)) return
        val revision = reference.removePrefix(PREFIX)
        if (boundIds[revision] != id) return
        if (failDiscards > 0) {
            if (failDiscards != Int.MAX_VALUE) failDiscards--
            throw CredentialProtectionException("fake keychain discard failed (test)")
        }
        items.remove(revision)
        boundIds.remove(revision)
    }

    companion object {
        const val PREFIX = "unidrive-keychain-v1:"
    }
}
