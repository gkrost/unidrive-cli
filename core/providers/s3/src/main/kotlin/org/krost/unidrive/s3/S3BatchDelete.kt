package org.krost.unidrive.s3

import kotlinx.coroutines.CancellationException
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.DeleteRequest
import org.slf4j.Logger

/**
 * [S3Provider.deleteMany] (gkrost/unidrive-cli#972): the file ids of [items] go to `DeleteObjects` up to
 * [S3Api.MAX_BATCH_DELETE] keys per call; a folder id (a trailing slash) and the empty key keep their single delete
 * ([single]). One answer per item, in order: null when its key is gone, else the error its own `deleteById` would have
 * thrown. A key S3 reports as not deleted fails every item that names it; a call that is refused or fails as a whole (a
 * vendor without `DeleteObjects`, a key it will not address) is asked key by key, except a refused sign-in, which answers every item that has not been
 * deleted and sends nothing more, so one bad item never takes the others with it.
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
    var authFailure: Throwable? = null
    for (batch in fileSlots.keys.chunked(S3Api.MAX_BATCH_DELETE)) {
        // A key XML cannot carry would break the whole body: it goes alone.
        val (inBody, alone) = batch.partition(S3Keys::isXmlSafe)
        // A refused sign-in is every later key's answer too: asking again, key by key, only repeats it.
        val refused = if (authFailure != null) null else refusalsOf(api, inBody, log) { authFailure = it }
        for (key in batch) {
            val error: Throwable? =
                when {
                    authFailure != null -> authFailure
                    key in alone || refused == null -> deleteKeyCatching(api, key)
                    else -> refused[key]
                }
            fileSlots.getValue(key).forEach { answers[it] = error }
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

/** What `DeleteObjects` refused of [keys] as the errors their own DELETE would raise; null when the call must be redone key by key (or [onAuth] saw the sign-in refused). */
@Suppress("TooGenericExceptionCaught") // a failed batch is retried key by key
private suspend fun refusalsOf(
    api: S3Api,
    keys: List<String>,
    log: Logger,
    onAuth: (Throwable) -> Unit,
): Map<String, Throwable>? =
    if (keys.isEmpty()) {
        emptyMap()
    } else {
        try {
            api.deleteMany(keys).associate { it.key to api.refusalError(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AuthenticationException) {
            onAuth(e)
            null
        } catch (e: Exception) {
            log.info("Batch delete failed ({}); deleting {} key(s) one by one", e.javaClass.simpleName, keys.size)
            null
        }
    }
