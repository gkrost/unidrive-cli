package org.krost.unidrive.onedrive

import io.ktor.client.request.setBody
import org.krost.unidrive.http.UploadProgress
import org.krost.unidrive.http.progressTrackingFileBody
import java.nio.file.Path
import org.krost.unidrive.onedrive.model.DriveItem
import org.krost.unidrive.onedrive.model.FileSystemInfo

// The simple (PUT .../content) upload bodies. [GraphApiService.uploadSimple] runs `setRequestBody` once per send
// attempt (a 401 refresh, a throttle retry): a consumed body is never reused, a retry builds its body anew.

/** The simple upload of an in-memory [content] (small callers and tests). */
internal suspend fun GraphApiService.uploadSimple(
    remotePath: String,
    content: ByteArray,
    fileSystemInfo: FileSystemInfo? = null,
    conflictBehavior: String = "replace",
    ifMatchETag: String? = null,
    // The existing item to replace in place, when the upload is an update addressed by id (see [SharedItemId]).
    itemId: String? = null,
): DriveItem = uploadSimple(remotePath, content.size.toLong(), { setBody(content) }, fileSystemInfo, conflictBehavior, ifMatchETag, itemId)

/**
 * #1084: the simple upload of [localPath] ([size] bytes), streamed in 64 KiB chunks with an explicit Content-Length
 * instead of read whole into one array (a humongous G1 object per file). Each send attempt opens the file anew, so a
 * retry re-sends the full content.
 */
internal suspend fun GraphApiService.uploadSimple(
    remotePath: String,
    localPath: Path,
    size: Long,
    fileSystemInfo: FileSystemInfo? = null,
    conflictBehavior: String = "replace",
    ifMatchETag: String? = null,
    itemId: String? = null,
): DriveItem =
    uploadSimple(
        remotePath,
        size,
        { setBody(progressTrackingFileBody(localPath, size, UploadProgress(size))) },
        fileSystemInfo,
        conflictBehavior,
        ifMatchETag,
        itemId,
    )
