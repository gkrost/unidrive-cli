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
 * `{"ok":false,"error":"<token or text>"}`: every verb's refusal. [error] is a stable token (`not_found`, `busy`, ...) or,
 * for a provider failure, its redacted text; the caller redacts.
 */
@Serializable
data class ErrorReply(
    @EncodeDefault val ok: Boolean = false,
    val error: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}
