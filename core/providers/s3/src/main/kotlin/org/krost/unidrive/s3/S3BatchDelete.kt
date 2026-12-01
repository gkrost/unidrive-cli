package org.krost.unidrive.s3

import kotlinx.coroutines.CancellationException
import org.krost.unidrive.DeleteRequest
import org.krost.unidrive.ProviderException
import org.slf4j.Logger

/**
 * [S3Provider.deleteMany] (gkrost/unidrive-cli#972): the file ids of [items] go to `DeleteObjects` up to
 * [S3Api.MAX_BATCH_DELETE] keys per call; a folder id (a trailing slash) and the empty key keep their single delete
 * ([single]). One answer per item, in order: null when its key is gone, else the error its own `deleteById` would have
 * thrown. A key S3 reports as not deleted fails every item that names it; a call that is refused or fails as a whole (a
 * vendor without `DeleteObjects`, a key it will not address) is asked key by key, so one bad item never takes the others with it.
 */
@Suppress("TooGenericExceptionCaught") // each failure is the item's own answer, handed back unchanged
internal suspend fun deleteFileKeys(
    api: S3Api,
    items: List<DeleteRequest>,
    log: Logger,
    single: suspend (DeleteRequest) -> Throwable?,
): List<Throwable?> {
    val answers = arrayOfNulls<Throwable>(items.size)
    val fileSlots = LinkedHashMap<String, MutableList<Int>>()
    for ((i, item) in items.withIndex()) {
        val key = item.remoteId.trimEnd('/')
        if (item.remoteId.endsWith('/') || key.isEmpty()) answers[i] = single(item) else fileSlots.getOrPut(key) { mutableListOf() } += i
    }
    for (batch in fileSlots.keys.chunked(S3Api.MAX_BATCH_DELETE)) {
        val failed =
            try {
                api.deleteMany(batch).toSet()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.info("Batch delete failed ({}); deleting {} key(s) one by one", e.javaClass.simpleName, batch.size)
                null
            }
        for (key in batch) {
            val error: Throwable? =
                when {
                    failed == null -> deleteKeyCatching(api, key)
                    key in failed -> ProviderException("S3 could not delete '$key'")
                    else -> null
                }
            for (i in fileSlots.getValue(key)) answers[i] = error
        }
    }
    return answers.toList()
}

@Suppress("TooGenericExceptionCaught") // the error is the key's answer, handed back unchanged
private suspend fun deleteKeyCatching(
    api: S3Api,
    key: String,
): Throwable? =
    try {
        api.delete(key)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e
    }
