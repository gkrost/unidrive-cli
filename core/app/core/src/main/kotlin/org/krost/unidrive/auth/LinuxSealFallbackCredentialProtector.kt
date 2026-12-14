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
    private val reachable: () -> Boolean = { (store as? LinuxSecretServiceCredentialProtector)?.isReachable() ?: true },
) : CredentialProtector {
    // The probe writes to the keyring (#1412): "yes" is kept for the process, "no" for [retryNoAfterMs], as the at-rest
    // default keeps them, not asked again on every read and write.
    @Volatile private var answeredYes = false

    @Volatile private var lastNoAt: Long? = null

    private fun storeAnswers(): Boolean {
        if (answeredYes) return true
        val no = lastNoAt
        if (no != null && clock() - no < retryNoAfterMs) return false
        return reachable().also { yes -> if (yes) answeredYes = true else lastNoAt = clock() }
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
        if (stored.startsWith(LinuxSecretServiceCredentialProtector.STORED_PREFIX)) return store.decode(id, stored)
        return if (sealedFile()) CredentialData(stored, true) else store.decode(id, stored)
    }

    // No store, no entry to remove: a sign-out on a host without one must not fail over it.
    override fun delete(id: String) {
        if (!sealedFile()) store.delete(id)
    }

    override fun discard(id: String, reference: String) = store.discard(id, reference)
}
