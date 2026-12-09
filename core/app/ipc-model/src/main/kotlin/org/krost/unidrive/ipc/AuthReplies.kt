@file:OptIn(ExperimentalSerializationApi::class)

package org.krost.unidrive.ipc

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What an unauthenticated connection reads from `daemon.status`: the version pair and that a handshake is required. */
@Serializable
data class MinimalStatusReply(
    @EncodeDefault val ok: Boolean = true,
    @SerialName("protocol_version") val protocolVersion: Int,
    @SerialName("engine_version") val engineVersion: String,
    @EncodeDefault @SerialName("auth_required") val authRequired: Boolean = true,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** The server's answer to `hello`: step 1 of the handshake, carrying the server nonce. */
@Serializable
data class HelloStepReply(
    @EncodeDefault val ok: Boolean = true,
    @EncodeDefault val step: Int = 1,
    val snonce: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** The server's answer to `hello.proof`: the granted scope and the server's own proof. */
@Serializable
data class HelloProofReply(
    @EncodeDefault val ok: Boolean = true,
    val scope: String,
    @SerialName("protocol_version") val protocolVersion: Int,
    val proof: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `forbidden`: the connection's [scope] does not reach the verb. */
@Serializable
data class ForbiddenReply(
    @EncodeDefault val ok: Boolean = false,
    @EncodeDefault val error: String = IpcErrorTokens.Forbidden.token,
    val scope: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/**
 * `rate_limited`: a read-scope connection past its provider budget (gkrost/unidrive-cli#1119, ipc-authentication.md
 * sections 1a and 6). [retryAfterMs] is how long until the budget takes the verb again; it rides in its own member,
 * never after `": "`, so [IpcErrorTokens.RateLimited] stays bare.
 */
@Serializable
data class RateLimitedReply(
    @EncodeDefault val ok: Boolean = false,
    @EncodeDefault val error: String = IpcErrorTokens.RateLimited.token,
    @SerialName("retry_after_ms") val retryAfterMs: Long,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/**
 * A refusal of the presence gate or of `presence.enroll` that names the [verb] it stopped. [enrolled] is written only
 * on a `presence_required` refusal, where it tells whether an anchor exists; absent otherwise.
 */
@Serializable
data class PresenceRefusalReply(
    @EncodeDefault val ok: Boolean = false,
    val error: String,
    val verb: String,
    val enrolled: Boolean? = null,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `presence.challenge`'s success: a single-use [nonce] and how long it lives. */
@Serializable
data class PresenceChallengeReply(
    @EncodeDefault val ok: Boolean = true,
    val nonce: String,
    @SerialName("expires_in_ms") val expiresInMs: Long,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `presence.enroll`'s success: whether an earlier anchor was [rotated] and the new anchor's fingerprint. */
@Serializable
data class PresenceEnrolledReply(
    @EncodeDefault val ok: Boolean = true,
    val rotated: Boolean,
    val anchor: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `handler_threw`: a handler raised while serving [verb]. [message] is the redacted text, written only to a full-scope connection. */
@Serializable
data class HandlerThrewReply(
    @EncodeDefault val ok: Boolean = false,
    @EncodeDefault val error: String = IpcErrorTokens.HandlerThrew.token,
    val verb: String,
    val message: String? = null,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}
