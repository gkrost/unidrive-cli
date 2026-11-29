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
@Suppress("LongParameterList") // the upload's facts and the body's opener; a record for them would only move the list
internal suspend fun GraphApiService.uploadSimple(
    remotePath: String,
    localPath: Path,
    size: Long,
    fileSystemInfo: FileSystemInfo? = null,
    conflictBehavior: String = "replace",
    ifMatchETag: String? = null,
    itemId: String? = null,
    // How the body gets at the file (the engine opens it late, when it writes the body): a caller whose file can be
    // locked retries the open itself (archive#802, review of gkrost/unidrive-cli#1115).
    open: () -> java.io.InputStream = { java.nio.file.Files.newInputStream(localPath) },
): DriveItem =
    uploadSimple(
        remotePath,
        size,
        { setBody(progressTrackingFileBody(localPath, size, UploadProgress(size), open = open)) },
        fileSystemInfo,
        conflictBehavior,
        ifMatchETag,
        itemId,
    )
