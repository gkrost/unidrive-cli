package org.krost.unidrive.http

import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import java.nio.file.Files
import java.nio.file.Path

/**
 * The streaming-upload body for Ktor PUTs: streams a file without buffering it in memory.
 *
 * **The close contract.** A body that was written in full ends with `flushAndClose()`. Any failure of the loop
 * (cancellation, a read error, a file that changed size) aborts the channel with that cause instead
 * (`channel.cancel(cause)`): a normal close would present the short body as a finished one, and the PUT's terminating
 * chunk frame would tell the server that all of it arrived. The abort is wrapped in `runCatching` so that a failure of
 * the channel itself cannot shadow the original cause; the original exception is rethrown.
 *
 * **The declared length.** Exactly `fileSize` bytes are written. A file that is shorter by the time it is read, or has
 * more bytes than declared, fails with an `IOException` ("file changed during upload") rather than sending a body that
 * disagrees with its Content-Length.
 *
 * **Backpressure.** `writeFully` suspends while the transport is slow, so the 64 KiB buffer bounds in-flight memory
 * whatever the file size.
 *
 * Use:
 * ```kotlin
 * httpClient.put(url) {
 *     timeout {
 *         requestTimeoutMillis = UploadTimeoutPolicy.computeRequestTimeoutMs(fileSize)
 *     }
 *     setBody(streamingFileBody(localPath, fileSize))
 * }
 * ```
 */
public fun streamingFileBody(
    localPath: Path,
    fileSize: Long,
    contentType: ContentType = ContentType.Application.OctetStream,
): OutgoingContent =
    // One body implementation for every streaming upload: [ProgressTrackingContent] carries the bounded
    // loop and the abort contract above, this call adds only the progress record its callers observe.
    // No watchdog consumes the record here, so the plain instance is a no-op in effect.
    ProgressTrackingContent(fileSize, contentType, UploadProgress(fileSize)) { Files.newInputStream(localPath) }
