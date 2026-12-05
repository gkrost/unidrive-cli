package org.krost.unidrive.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** PKCE (RFC 7636) helpers for OAuth 2.0 authorization-code flows. */
public object Pkce {
    /**
     * A fresh code verifier (RFC 7636 section 4.1): 32 random bytes, URL-Base64 without padding. Every flow MUST
     * use a new one; the verifier goes to the token endpoint, its [generateChallenge] to the authorization endpoint.
     */
    public fun generateVerifier(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** The `S256` code challenge of [verifier] (RFC 7636 section 4.2): SHA-256 of its ASCII bytes, URL-Base64 without padding. */
    public fun generateChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}
