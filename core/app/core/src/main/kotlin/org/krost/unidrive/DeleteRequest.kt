package org.krost.unidrive

import kotlinx.coroutines.CancellationException

/**
 * One item of a batched delete by cloud id (gkrost/unidrive-cli#831): [remoteId] names the item, [remotePath] is carried for
 * messages and for the per-item fallback, [isFolder] is the tracked kind, advisory like [TypedDeleteProvider]'s hint.
 */
data class DeleteRequest(
    val remoteId: String,
    val remotePath: String,
    val isFolder: Boolean,
)

/** One item of [CloudProvider.deleteMany]'s default loop: null when it was deleted, else its error. A cancellation propagates. */
@Suppress("TooGenericExceptionCaught") // the error is the item's answer, handed back to its caller unchanged
suspend fun CloudProvider.deleteOneCatching(item: DeleteRequest): Throwable? =
    try {
        if (this is TypedDeleteProvider) deleteById(item.remoteId, item.remotePath, item.isFolder) else deleteById(item.remoteId, item.remotePath)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e
    }
