package org.krost.unidrive.auth

import org.slf4j.LoggerFactory

/**
 * The Linux at-rest default of the OneDrive and Dropbox tokens and of config.toml's secret fields (#1174, #1175): the
 * Secret Service where one answers, else the owner-only file (or the plain field) as before, so a headless host without
 * a secret store keeps working. Internxt keeps the strict [LinuxSecretServiceCredentialProtector], which never falls back.
 *
 * - [protect] stores in the Secret Service; when none answers it returns the value itself (plaintext) and logs once
 *   which protection the credentials have. A store that fails while it is being written to counts as absent for the
 *   rest of the process: plaintext is written only where nothing else is there.
 * - [decode] of a Secret Service reference always asks the store, and its failure propagates (a locked keyring is not
 *   "signed out"). A value without the reference reads as unprotected while a store answers, so the credential store's
 *   rewrite (and config.toml's start migration) moves it into the store; with no store it reads as protected, so it is
 *   not rewritten on every read.
 *
 * [reachable] is asked once per instance; the process-wide default is [system].
 */
public class LinuxAtRestCredentialProtector(
    private val store: CredentialProtector = LinuxSecretServiceCredentialProtector(),
    private val reachable: () -> Boolean = { (store as? LinuxSecretServiceCredentialProtector)?.isReachable() ?: true },
) : CredentialProtector {
    @Volatile private var available: Boolean? = null

    @Volatile private var told = false

    /** Whether a Secret Service answers in this process (asked once; false after a failed write). */
    public fun storeAvailable(): Boolean = available ?: reachable().also { available = it }

    override fun protect(id: String, plaintext: String): String {
        if (storeAvailable()) {
            try {
                return store.protect(id, plaintext)
            } catch (e: CredentialProtectionException) {
                available = false
                log.warn("The Secret Service did not take a credential ({}); kept in an owner-only file, not encrypted", e.message)
            }
        }
        tellPlaintext()
        return plaintext
    }

    override fun decode(id: String, stored: String): CredentialData {
        if (stored.startsWith(LinuxSecretServiceCredentialProtector.STORED_PREFIX)) return store.decode(id, stored)
        return CredentialData(stored, !storeAvailable())
    }

    // No store, no entry to remove: a sign-out on a host without one must not fail over it.
    override fun delete(id: String) {
        if (storeAvailable()) store.delete(id)
    }

    override fun discard(id: String, reference: String) {
        if (reference.startsWith(LinuxSecretServiceCredentialProtector.STORED_PREFIX)) store.discard(id, reference)
    }

    private fun tellPlaintext() {
        if (told) return
        told = true
        log.warn(
            "No Secret Service answered: OneDrive and Dropbox tokens and config.toml secret fields are kept in owner-only " +
                "files, not encrypted. Install libsecret-tools and unlock the user keyring, or turn on `vault seal-credentials`",
        )
    }

    public companion object {
        private val log = LoggerFactory.getLogger(LinuxAtRestCredentialProtector::class.java)

        /** The process-wide instance over the real `secret-tool`, so the store is asked once per process. */
        public val system: LinuxAtRestCredentialProtector by lazy { LinuxAtRestCredentialProtector() }
    }
}
