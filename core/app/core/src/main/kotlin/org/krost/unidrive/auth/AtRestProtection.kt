package org.krost.unidrive.auth

import java.nio.file.Files
import java.nio.file.Path

/**
 * What protects a stored credential, read from its on-disk form alone (no store is asked, no value is decoded): `doctor`
 * names it per credential file and config.toml secret field, and a sign-in or `profile add` that leaves [PLAINTEXT]
 * where a protection was expected says so (#1174, #1175). [SEALED] is the vault-key seal over any platform layer.
 */
public enum class AtRestProtection(public val token: String) {
    SEALED("sealed"),
    SECRET_SERVICE("secret_service"),
    DPAPI("dpapi"),
    KEYCHAIN("keychain"),
    PLAINTEXT("plaintext"),
    ;

    public companion object {
        /** The protection of a stored value (a credential file's content, or a config.toml secret field). */
        public fun of(stored: String): AtRestProtection =
            when {
                stored.startsWith(KeyedCredentialProtector.PREFIX) -> SEALED
                stored.startsWith(LinuxSecretServiceCredentialProtector.STORED_PREFIX) -> SECRET_SERVICE
                stored.startsWith(WindowsDpapiCredentialProtector.PREFIX) -> DPAPI
                stored.startsWith(MacKeychainCredentialProtector.STORED_PREFIX) -> KEYCHAIN
                else -> PLAINTEXT
            }

        /** The protection of [file]'s content, null when it does not exist or cannot be read. */
        public fun ofFile(file: Path): AtRestProtection? = runCatching { of(Files.readString(file)) }.getOrNull()
    }
}
