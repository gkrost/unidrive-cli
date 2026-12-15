@file:OptIn(ExperimentalSerializationApi::class)

package org.krost.unidrive.ipc

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * `quota.refresh`'s success (#1319): [quota] is daemon.status's `quota` object, [fromCache] false when its values come from
 * a fetch made or joined for this request. Both are absent for a provider without an account quota, as daemon.status's
 * `quota` is: the line is then `{"ok":true}`.
 */
@Serializable
data class QuotaRefreshReply(
    @EncodeDefault val ok: Boolean = true,
    val quota: JsonElement? = null,
    @SerialName("from_cache") val fromCache: Boolean? = null,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}
