package org.krost.unidrive.auth

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/**
 * The Linux at-rest default of the OneDrive and Dropbox tokens and of config.toml's secret fields (#1174, #1175): the
 * Secret Service where one answers, else the owner-only file (or the plain field) as before, so a headless host without
 * a secret store keeps working. Internxt keeps the strict [LinuxSecretServiceCredentialProtector], which never falls back.
 *
 * - [protect] stores in the Secret Service. Plaintext is written only where no store answered the probe, and never over
 *   a credential file that holds a store reference now: a store that answered and then fails a write, or a file whose
 *   reference cannot be renewed because the store went away, is a [CredentialBackendUnavailableException] (the old file
 *   stays as it was; the caller retries as for a locked keyring). Plaintext is logged once.
 * - [decode] of a Secret Service reference always asks the store, and its failure propagates (a locked keyring is not
 *   "signed out"). A value without the reference reads as unprotected while a store answers, so the credential store's
 *   rewrite (and config.toml's start migration) moves it into the store; with no store it reads as protected, so it is
 *   not rewritten on every read.
 *
 * [reachable] (a `secret-tool` lookup, up to its timeout on a keyring that waits for an unlock prompt) is asked at the
 * first [protect], [decode] of a plain value or [delete]; "yes" is kept for the process, "no" for [retryNoAfterMs], so
 * a daemon that started before the keyring was unlocked finds it later. The process-wide default is [system].
 */
public class LinuxAtRestCredentialProtector(
    private val store: CredentialProtector = LinuxSecretServiceCredentialProtector(),
    private val retryNoAfterMs: Long = DEFAULT_RETRY_NO_AFTER_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val reachable: () -> Boolean = { (store as? LinuxSecretServiceCredentialProtector)?.isReachable() ?: true },
) : CredentialProtector {
    /** True: a store answered. Otherwise the time of the last "no" (null: not asked yet). */
    @Volatile private var answeredYes = false

    @Volatile private var lastNoAt: Long? = null

    @Volatile private var told = false

    /** Whether a Secret Service answers in this process ("no" is asked again after [retryNoAfterMs]). */
    public fun storeAvailable(): Boolean {
        if (answeredYes) return true
        val no = lastNoAt
        if (no != null && clock() - no < retryNoAfterMs) return false
        return reachable().also { yes -> if (yes) answeredYes = true else lastNoAt = clock() }
    }

    override fun protect(id: String, plaintext: String): String {
        if (storeAvailable()) {
            // A store that answered and then refuses a write is a failure, never a reason to write plaintext.
            return try {
                store.protect(id, plaintext)
            } catch (e: CredentialProtectionException) {
                throw e as? CredentialBackendUnavailableException
                    ?: CredentialBackendUnavailableException(e.message ?: "the Secret Service did not take the credential", e)
            }
        }
        if (holdsStoreReference(id)) {
            throw CredentialBackendUnavailableException(
                "$id is kept in the Secret Service, which does not answer now; not replaced with a plain-text copy " +
                    "(unlock the user keyring and retry)",
            )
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

        /** How long a "no Secret Service" answer is kept before the store is asked again. */
        public const val DEFAULT_RETRY_NO_AFTER_MS: Long = 5 * 60 * 1000L

        /** The process-wide instance over the real `secret-tool`, so the store is asked once per process. */
        public val system: LinuxAtRestCredentialProtector by lazy { LinuxAtRestCredentialProtector() }

        private val REFERENCE_HEADS =
            listOf(
                LinuxSecretServiceCredentialProtector.STORED_PREFIX,
                KeyedCredentialProtector.PREFIX + LinuxSecretServiceCredentialProtector.STORED_PREFIX,
            )

        /**
         * The credential file at [id] (the store's id is its path) holds a Secret Service reference now, sealed or not. A
         * config.toml id never does: its references are per field, and a field the store cannot read is left untouched.
         */
        private fun holdsStoreReference(id: String): Boolean =
            runCatching {
                Files.newBufferedReader(Path.of(id)).use { reader ->
                    val head = CharArray(REFERENCE_HEADS.maxOf { it.length })
                    val n = reader.read(head)
                    n > 0 && REFERENCE_HEADS.any { String(head, 0, n).startsWith(it) }
                }
            }.getOrDefault(false)
    }
}
