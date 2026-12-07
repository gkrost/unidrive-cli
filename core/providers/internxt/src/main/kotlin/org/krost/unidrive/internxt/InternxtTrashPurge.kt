package org.krost.unidrive.internxt

import kotlinx.coroutines.delay
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.krost.unidrive.ProviderException
import org.krost.unidrive.TrashItem
import org.krost.unidrive.TrashPurgeOutcome
import org.krost.unidrive.http.throttleWaitMs
import java.io.IOException

private val log = org.slf4j.LoggerFactory.getLogger("org.krost.unidrive.internxt.TrashPurge")

// The statuses a purge attempt is tried again for, after a fresh listing: the rate limit and the unavailable server (no
// effect to repeat), and the gateway errors 500/502/504, whose origin may have committed the delete.
private val PURGE_RETRIED_STATUSES = setOf(429, 500, 502, 503, 504)
private val PURGE_AMBIGUOUS_STATUSES = setOf(500, 502, 504)
private const val PURGE_MAX_ATTEMPTS = 3

/** The `{items: [{uuid, type}]}` body of the trash add and the trash purge (`MoveItemsToTrashDto`, `DeleteItemsDto`). */
internal fun trashItemsBody(items: List<Pair<String, String>>): String =
    buildJsonObject {
        putJsonArray("items") {
            items.forEach { (uuid, type) ->
                addJsonObject {
                    put("uuid", uuid)
                    put("type", type)
                }
            }
        }
    }.toString()

/**
 * The selective purge of [InternxtProvider.purgeTrash]. `DELETE /storage/trash` deletes by uuid with no trashed-status
 * condition, so the trash is listed again ([listTrash], a fresh walk of the server's pages) right before every delete
 * request, and only the requested items still in that listing (same uuid, same kind) are sent; the others are skipped and
 * answered as such. The items go in calls of at most [TRASH_BATCH_MAX], each behind its own fresh listing.
 *
 * A refused delete is never sent again as it was: a 429/5xx answer is followed by a new listing, and only what is still in
 * the trash is sent again (at most [PURGE_MAX_ATTEMPTS] attempts per call). An item gone from the trash after a 500/502/504
 * of our own delete is counted as purged: that attempt most likely committed (the server deletes a request in chunks of
 * 10, so part of it may have). After the last attempt failed so, the trash is listed once more and only what is still
 * there makes the purge fail. Any other failure reaches the caller; once items were purged, it says how many.
 */
internal suspend fun purgeInternxtTrashItems(
    api: InternxtApiService,
    items: List<TrashItem>,
    listTrash: suspend () -> List<TrashItem>,
): TrashPurgeOutcome {
    val requested = items.distinctBy { it.purgeKey() }
    val purged = ArrayList<TrashItem>()
    val skipped = ArrayList<TrashItem>()
    for (call in requested.chunked(TRASH_BATCH_MAX)) {
        try {
            purgeOneCall(api, call, listTrash, purged, skipped)
        } catch (e: ProviderException) {
            throw afterPartialPurge(e, e.message, purged.size, requested.size)
        } catch (e: IOException) {
            throw afterPartialPurge(e, e.javaClass.simpleName, purged.size, requested.size)
        }
    }
    return TrashPurgeOutcome(purged, skipped)
}

// A failure once items are gone for good names how many: the same command run again refuses those as not in the trash, so
// the caller must learn it here. An I/O failure is worded by its type only (its message could quote a response).
private fun afterPartialPurge(
    e: Exception,
    reason: String?,
    purgedCount: Int,
    requestedCount: Int,
): Exception =
    if (purgedCount == 0) {
        e
    } else {
        ProviderException(
            "$purgedCount of $requestedCount item(s) were purged before the failure: $reason",
            cause = e,
            requestId = (e as? ProviderException)?.requestId,
            httpStatus = (e as? ProviderException)?.httpStatus,
        )
    }

private fun TrashItem.purgeKey(): Pair<String, Boolean> = id to isFolder

// One delete call's items: list, send what is still trashed, and on a retried refusal list again before the next send.
// After the last attempt's 500/502/504 the trash is listed once more without a send: what is gone counts as purged.
private suspend fun purgeOneCall(
    api: InternxtApiService,
    call: List<TrashItem>,
    listTrash: suspend () -> List<TrashItem>,
    purged: MutableList<TrashItem>,
    skipped: MutableList<TrashItem>,
) {
    var pending = call
    var ambiguous = false
    var attempt = 0
    var lastFailure: InternxtApiException? = null
    while (true) {
        val trashed = listTrash().mapTo(HashSet()) { it.purgeKey() }
        val (present, gone) = pending.partition { it.purgeKey() in trashed }
        if (gone.isNotEmpty()) {
            log.info("Internxt trash purge: {} requested item(s) no longer in the trash (ambiguous earlier attempt: {})", gone.size, ambiguous)
        }
        (if (ambiguous) purged else skipped).addAll(gone)
        pending = present
        if (present.isEmpty()) return
        lastFailure?.let { throw it }
        val failure =
            try {
                api.deleteTrashedItems(present.map { it.id to if (it.isFolder) "folder" else "file" })
                null
            } catch (e: InternxtApiException) {
                e
            }
        if (failure == null) {
            purged.addAll(present)
            return
        }
        attempt++
        val last = attempt >= PURGE_MAX_ATTEMPTS
        // Only the last attempt's ambiguous failure waits for one more listing; every other end of the ladder throws here.
        if (failure.statusCode !in PURGE_RETRIED_STATUSES || (last && failure.statusCode !in PURGE_AMBIGUOUS_STATUSES)) throw failure
        if (last) lastFailure = failure
        ambiguous = ambiguous || failure.statusCode in PURGE_AMBIGUOUS_STATUSES
        val waitMs =
            throttleWaitMs(
                failure.retryAfterMs,
                1000L shl (attempt - 1),
                InternxtApiService.MIN_THROTTLE_WAIT_MS,
                InternxtApiService.MAX_THROTTLE_WAIT_MS,
            )
        log.warn("Internxt trash purge answered {} on attempt {}/{}; listing the trash again in {} ms", failure.statusCode, attempt, PURGE_MAX_ATTEMPTS, waitMs)
        delay(waitMs)
    }
}
