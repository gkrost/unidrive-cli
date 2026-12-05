package org.krost.unidrive

import kotlinx.serialization.json.JsonElement
import java.time.Instant

/**
 * Result of [ProviderFactory.beginInteractiveAuth]. A map rather than a typed subclass per flow keeps :app:mcp
 * provider-agnostic: each provider fills its own JSON keys and the MCP handler embeds them verbatim.
 */
data class BeginAuthResult(
    /** Opaque handle the caller passes to completeInteractiveAuth. */
    val continuationHandle: String,
    /**
     * Provider-supplied JSON keys with TYPED values, so numbers reach MCP clients as JSON numbers.
     *
     * Iteration order matters: the MCP handler emits the keys in that order. Construct via [BeginAuthResult.of],
     * which copies into a [LinkedHashMap]; a direct constructor call must pass one itself.
     */
    val fields: Map<String, JsonElement>,
    /** Wall-clock deadline after which the handle is invalid. */
    val expiresAt: Instant,
    /** Provider-suggested polling interval, if applicable. */
    val retryAfterSeconds: Long? = null,
) {
    companion object {
        /** Preferred entry point: copies [fields] into a [LinkedHashMap] to freeze the iteration order. */
        fun of(
            continuationHandle: String,
            fields: Map<String, JsonElement>,
            expiresAt: Instant,
            retryAfterSeconds: Long? = null,
        ): BeginAuthResult =
            BeginAuthResult(
                continuationHandle = continuationHandle,
                fields = LinkedHashMap(fields),
                expiresAt = expiresAt,
                retryAfterSeconds = retryAfterSeconds,
            )
    }
}

/** Outcome of [ProviderFactory.completeInteractiveAuth]. */
sealed class CompleteAuthResult {
    /**
     * Tokens persisted to disk under profileDir; caller may proceed. [account] is the signed-in account's
     * display name when the provider could say it (personal data: never logged), else null.
     */
    data class Success(
        val account: String? = null,
    ) : CompleteAuthResult()

    /** Auth not finished — poll again after [retryAfterSeconds]. */
    data class Pending(
        val retryAfterSeconds: Long,
    ) : CompleteAuthResult()

    /** Terminal failure with a user-displayable message. */
    data class Failure(
        val message: String,
        val reason: Reason? = null,
    ) : CompleteAuthResult()

    /** Machine-readable categories for terminal device-code failures. */
    enum class Reason {
        EXPIRED,
        UNKNOWN_HANDLE,
        ACCESS_DENIED,

        /** Another user than the profile's ([AccountOwner]) signed in; nothing was stored. */
        ACCOUNT_CHANGED,

        /** The profile has a stored user and the provider did not say who signed in; nothing was stored. */
        ACCOUNT_UNVERIFIED,
    }
}
