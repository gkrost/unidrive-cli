@file:OptIn(ExperimentalSerializationApi::class)

package org.krost.unidrive.ipc

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** `{"ok":true}`: the success of a verb that answers nothing else. */
@Serializable
data class OkReply(
    @EncodeDefault val ok: Boolean = true,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/**
 * `{"ok":false,"error":"<token>"}` with the optional `{"message":"…"}` of contract level 31 (`error.tokens:v1`):
 * every verb's refusal. [error] is a stable token of [IpcErrorTokens] — bare, or `"<token>: <parameter>"` for a
 * parameterised one. Since level 31 the provider's own free text no longer rides in [error]: it answers
 * [IpcErrorTokens.ProviderError] and the caller puts the redacted text in [message] (omitted when null, so a
 * refusal without one is the line an older client always read).
 */
@Serializable
data class ErrorReply(
    @EncodeDefault val ok: Boolean = false,
    val error: String,
    val message: String? = null,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}
