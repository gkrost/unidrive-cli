package org.krost.unidrive.auth

/** Protects serialized credentials before they are persisted by [CredentialStore]. */
public interface CredentialProtector {
    public fun protect(id: String, plaintext: String): String

    /** [CredentialData.protected] is false for legacy plaintext. */
    public fun decode(id: String, stored: String): CredentialData

    public fun delete(id: String)

    public fun discard(id: String, reference: String) = Unit
}

public data class CredentialData(
    val plaintext: String,
    val protected: Boolean,
)

/** A protection backend failure must never be treated as a missing credential. */
public open class CredentialProtectionException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/** The backend could not be asked (service not running, keyring locked, timeout) and may answer later, unlike a completed lookup that found nothing. */
public open class CredentialBackendUnavailableException(message: String, cause: Throwable? = null) :
    CredentialProtectionException(message, cause)

/**
 * #1412: the Linux at-rest default could not move a credential file that exists and holds no store reference into the
 * store now (a locked keyring). Nothing was written: the file stays as it is. [CredentialStore] still reads it, and
 * keeps a plain token plain; everyone else sees a [CredentialBackendUnavailableException].
 */
public class CredentialUpgradeRefusedException(message: String, cause: Throwable? = null) :
    CredentialBackendUnavailableException(message, cause)

/** The credential is sealed under the vault key and this process holds no key: neither missing nor corrupt. */
public class CredentialLockedException(message: String) : CredentialProtectionException(message)

/**
 * The owner-only file itself as a protector: the value is written as it is. [KeyedCredentialProtector] seals over it
 * where the host has no platform store for a provider (OneDrive and Dropbox on Linux).
 */
public object OwnerOnlyFileProtector : CredentialProtector {
    override fun protect(id: String, plaintext: String): String = plaintext

    override fun decode(id: String, stored: String): CredentialData = CredentialData(stored, true)

    override fun delete(id: String) = Unit
}
