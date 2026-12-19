package org.krost.unidrive.onedrive

import org.krost.unidrive.RemoteConflictException
import org.krost.unidrive.onedrive.model.DriveItem
import org.krost.unidrive.onedrive.model.FileSystemInfo
import java.time.Instant

/**
 * #968: the time a client sets on a file after its upload. Graph keeps the client's times in the item's `fileSystemInfo`
 * facet (the provider lists its `lastModifiedDateTime` as the item's time), and one PATCH by id changes it without the
 * bytes. Only the modification time is sent; the creation time stays. [ifMatchETag] is the eTag of the version the engine
 * recorded: Graph's 412 says the item moved on since, and is a [RemoteConflictException], so a time change never lands on a
 * version the engine has not seen. Answers the item as Graph reports it after the change (a new eTag, the same content hash).
 */
internal suspend fun GraphApiService.patchModifiedTime(
    itemId: String,
    modified: Instant,
    ifMatchETag: String?,
): DriveItem =
    try {
        patchFileSystemInfo(itemId, FileSystemInfo(lastModifiedDateTime = modified.toString()), ifMatchETag)
    } catch (e: GraphApiException) {
        if (e.statusCode != PRECONDITION_FAILED) throw e
        throw RemoteConflictException("The item changed in OneDrive since its version was recorded", e, e.requestId)
    }

private const val PRECONDITION_FAILED = 412
