package org.krost.unidrive.auth

/**
 * The Linux protector of the Internxt mnemonic. Unsealed it is the strict Secret Service and never falls back to a
 * file. With credential sealing on ([sealOn]) and no Secret Service answering, it stores the value as it is, so the
 * [KeyedCredentialProtector] around it leaves the vault-key seal over the owner-only file, as for the OAuth tokens
 * (#1295). A reference to the store always goes to the store.
 */
public class LinuxSealFallbackCredentialProtector(
    private val store: CredentialProtector = LinuxSecretServiceCredentialProtector(),
    private val sealOn: () -> Boolean = { CredentialSeal.current()?.enabled == true },
    private val retryNoAfterMs: Long = LinuxAtRestCredentialProtector.DEFAULT_RETRY_NO_AFTER_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val probe: () -> SecretServiceState = {
        (store as? LinuxSecretServiceCredentialProtector)?.probe() ?: SecretServiceState.OK
    },
) : CredentialProtector {
    // The probe writes to the keyring (#1412): OK and LOCKED are kept for the process, no store for [retryNoAfterMs], as
    // the at-rest default keeps them, not asked again on every read and write.
    @Volatile private var kept: SecretServiceState? = null

    @Volatile private var lastNoAt: Long? = null

    private fun storeAnswers(): Boolean {
        kept?.let { return it == SecretServiceState.OK }
        val no = lastNoAt
        if (no != null && clock() - no < retryNoAfterMs) return false
        val state = probe()
        if (state == SecretServiceState.OK || state == SecretServiceState.LOCKED) kept = state else lastNoAt = clock()
        return state == SecretServiceState.OK
    }

    private fun sealedFile(): Boolean = sealOn() && !storeAnswers()

    override fun protect(id: String, plaintext: String): String {
        if (sealedFile()) return plaintext
        return try {
            store.protect(id, plaintext)
        } catch (e: CredentialBackendUnavailableException) {
            if (sealOn()) throw e
            throw CredentialBackendUnavailableException("${e.message}; without a keyring, `vault seal-credentials on` keeps it under the vault key instead", e)
        }
    }

    override fun decode(id: String, stored: String): CredentialData {
        if (stored.startsWith(LinuxSecretServiceCredentialProtector.STORED_PREFIX)) {
            // A store entry read back proves the keyring open now: a kept LOCKED is asked again at the next need.
            return store.decode(id, stored).also { if (kept == SecretServiceState.LOCKED) kept = null }
        }
        return if (sealedFile()) CredentialData(stored, true) else store.decode(id, stored)
    }

    // A file kept in the store (sealed or not) always takes its entry with it, and a failure surfaces, so no secret is
    // orphaned in the keyring. Otherwise no store, no entry to remove: a sign-out on a host without one must not fail.
    override fun delete(id: String) {
        if (LinuxAtRestCredentialProtector.holdsStoreReference(id) || !sealedFile()) store.delete(id)
    }

    override fun discard(id: String, reference: String) = store.discard(id, reference)
}
