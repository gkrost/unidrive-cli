@file:OptIn(ExperimentalSerializationApi::class)

package org.krost.unidrive.ipc

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** The line as a JSON object, for a caller (the CLI's `--json` output) that holds its reply as one. Same members, same order. */
fun IpcLine.toJsonObject(): JsonObject = IpcWire.json.parseToJsonElement(encode()) as JsonObject

/**
 * The success of `auth.login`, `auth.check` and a finished `auth.complete` (and the CLI's `--json` of the same steps).
 * [account] is absent, not null, where the provider does not say it.
 */
@Serializable
data class SignedInReply(
    @EncodeDefault val ok: Boolean = true,
    val profile: String,
    @EncodeDefault val status: String = "authenticated",
    val account: String? = null,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `auth.complete`'s success while the user has not finished the flow: poll again after [retryAfterSeconds]. */
@Serializable
data class SignInPendingReply(
    @EncodeDefault val ok: Boolean = true,
    val profile: String,
    @EncodeDefault val status: String = "pending",
    @SerialName("retry_after_seconds") val retryAfterSeconds: Long,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `share.create`'s success: the link. */
@Serializable
data class ShareCreatedReply(
    @EncodeDefault val ok: Boolean = true,
    val url: String,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** `trash.restore`'s success; [path] is `null` (written) where the provider cannot name the restored path. */
@Serializable
data class TrashRestoredReply(
    @EncodeDefault val ok: Boolean = true,
    @EncodeDefault val result: String = "restored",
    val path: String?,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}

/** One item of `trash.list`; a member the provider does not report is `null` (written). */
@Serializable
data class TrashListItem(
    val id: String,
    val name: String,
    @SerialName("is_folder") val isFolder: Boolean,
    @SerialName("original_path") val originalPath: String?,
    @SerialName("deleted_at_ms") val deletedAtMs: Long?,
    val size: Long?,
    @SerialName("parent_live") val parentLive: Boolean?,
)

/**
 * `trash.list`'s success: a page of items, [total] (every item under the prefix at this listing, not only the page's; contract
 * level 34) and the cursor of the next page (`null`, written, on the last).
 */
@Serializable
data class TrashListReply(
    @EncodeDefault val ok: Boolean = true,
    val items: List<TrashListItem>,
    val total: Int,
    @SerialName("next_cursor") val nextCursor: String?,
) : IpcLine {
    override fun encode(): String = IpcWire.encode(serializer(), this)
}
