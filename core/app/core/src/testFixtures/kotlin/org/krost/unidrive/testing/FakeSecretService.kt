package org.krost.unidrive.testing

import org.krost.unidrive.auth.CredentialBackendUnavailableException
import org.krost.unidrive.auth.CredentialData
import org.krost.unidrive.auth.CredentialProtectionException
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.auth.LinuxAtRestCredentialProtector
import org.krost.unidrive.auth.LinuxSecretServiceCredentialProtector
import java.util.UUID

/**
 * An in-memory Secret Service for tests (never the real keyring): references in the real protector's on-disk form
 * (`unidrive-secret-service-v1:<revision>`), each bound to the credential id it was stored under. [reachable] false is a
 * host without one; [failProtects] makes the next stores fail (a keyring that will not take a write).
 */
class FakeSecretService : CredentialProtector {
    var reachable: Boolean = true
    var failProtects: Int = 0
    private val items = mutableMapOf<Pair<String, String>, String>()

    /** Every secret the store holds, for asserting where a value went. */
    val secrets: Collection<String> get() = items.values

    override fun protect(id: String, plaintext: String): String {
        if (!reachable) throw CredentialBackendUnavailableException("fake Secret Service is not there (test)")
        if (failProtects > 0) {
            failProtects--
            throw CredentialBackendUnavailableException("fake Secret Service refused the write (test)")
        }
        val revision = UUID.randomUUID().toString()
        items[id to revision] = plaintext
        return LinuxSecretServiceCredentialProtector.STORED_PREFIX + revision
    }

    override fun decode(id: String, stored: String): CredentialData {
        if (!stored.startsWith(LinuxSecretServiceCredentialProtector.STORED_PREFIX)) return CredentialData(stored, false)
        if (!reachable) throw CredentialBackendUnavailableException("fake Secret Service is not there (test)")
        val secret = items[id to stored.removePrefix(LinuxSecretServiceCredentialProtector.STORED_PREFIX)]
            ?: throw CredentialProtectionException("fake Secret Service has no entry for this credential (test)")
        return CredentialData(secret, true)
    }

    override fun delete(id: String) {
        items.keys.removeAll { it.first == id }
    }

    override fun discard(id: String, reference: String) {
        items.remove(id to reference.removePrefix(LinuxSecretServiceCredentialProtector.STORED_PREFIX))
    }

    /** The Linux at-rest default over this store, as `CredentialProtectors.atRestDefaultOrNull` builds it on Linux. */
    fun atRest(): LinuxAtRestCredentialProtector = LinuxAtRestCredentialProtector(this) { reachable }
}
