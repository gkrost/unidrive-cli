package org.krost.unidrive.onedrive

import org.krost.unidrive.io.LogPath
import org.slf4j.LoggerFactory

private val abandonLog = LoggerFactory.getLogger("org.krost.unidrive.onedrive.OneDriveAbandonedUpload")

/**
 * gkrost/universal-drive-core#1385: the upload of the new file at [remotePath] is given up for good (the mount deletes its
 * never-uploaded row). A cancelled upload keeps its session for a resume, and on OneDrive Personal a `fail` session has created
 * an empty item at the name (#69), so the cloud would keep an empty file that no row names.
 *
 * The stored session is cancelled on the server and forgotten; that `DELETE` also removes the session's empty item (#69,
 * measured on a test account). An item still there (the cancel failed, the session had expired or was lost) is deleted only
 * when it is the one this profile's session reserved ([UploadReservationStore], by id) and still an empty file, and only under
 * the eTag it was seen with. Never deleted: an item of another id at the name (someone's file), the reserved item once it holds
 * bytes (the upload's own final chunk landed after all, or another client wrote into it), and one that changed between the
 * lookup and the delete (a 412). A transient failure is thrown, so the caller keeps its row and asks again; a terminal refusal
 * is logged and the item stays, so that a refusal a retry cannot change never makes the local file undeletable.
 */
internal suspend fun GraphApiService.abandonNewUpload(remotePath: String) {
    discardStoredSession(remotePath)
    val reserved = uploadReservations.reservedId(remotePath) ?: return
    val item =
        try {
            getItemByPath(remotePath)
        } catch (e: GraphApiException) {
            if (e.statusCode == 404) uploadReservations.release(remotePath)
            if (e.statusCode == 404 || isTerminal(e)) return
            throw e
        }
    val emptyFile = !item.isFolder && item.file != null && item.size == 0L
    if (item.id != reserved || !emptyFile || item.eTag == null) return
    try {
        deleteItem(item.id, item.eTag)
    } catch (e: GraphApiException) {
        if (!isTerminal(e)) throw e
        abandonLog.warn("The empty item an abandoned upload reserved at {} stays: its delete answered {}", LogPath.of(remotePath), e.statusCode)
        abandonLog.debug("The empty item an abandoned upload reserved at {} stays: its delete answered {}", remotePath, e.statusCode)
        return
    }
    uploadReservations.release(remotePath)
    abandonLog.info("Removed the empty item the abandoned upload of {} had reserved", LogPath.of(remotePath))
}

// A 4xx that asking again cannot change (408 and 429 can): 412 among them, the item changed since it was seen.
private fun isTerminal(e: GraphApiException): Boolean = e.statusCode in 400..499 && e.statusCode != 408 && e.statusCode != 429
