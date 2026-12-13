package org.krost.unidrive.hydration

import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * #1407 stage 3: an async `open_read` with `"stream":true` tells its client where the download writes, while it writes.
 *
 * The coroutine-context mark of such a read ([AsyncOpenReads] sets it); [reportingDownloadProgress] then runs [watchStreamedRead]
 * beside the wait for the download.
 */
internal class StreamedRead : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<StreamedRead>
}

/**
 * The download of a streamed read started over after bytes of its staging file were visible to the client (a provider retry
 * from zero, an abandoned stalled attempt, another provider file): what the client read may belong to another attempt, so the
 * read ends with `version_changed` and the client dehydrates and opens again. No silent retry (owner decision, #1407).
 */
internal class StreamRestartedException(
    message: String,
) : RuntimeException(message)

/** How often the staging file of a streamed read is looked at: a `stream_ready` is sent within this of the file appearing. */
internal const val STREAM_POLL_MS = 25L

/**
 * Sends `stream_ready` for [handleId] once the download of [path] has a staging file, and ends the read with
 * [StreamRestartedException] if that download starts over after bytes were visible. Runs until the caller cancels it (the wait
 * for the download ended).
 *
 * The staging file only grows while an attempt runs (the providers append in order), so "started over" is: the abandoned-attempt
 * count moved, the file is shorter than it was seen, or the bytes now live in another provider file. The move of the provider's
 * file to the mount's own name at the end of an attempt is not a restart. Before any byte was visible a restart is not one
 * either: `stream_ready` is sent again when the file changed, and the latest one is the one to read.
 */
internal suspend fun watchStreamedRead(
    path: String,
    handleId: String,
    stagingOf: (String) -> StagedDownload?,
    totalOf: (String) -> Long,
    emit: (HydrationEvent) -> Boolean,
    pollMs: Long = STREAM_POLL_MS,
) {
    var announced: Path? = null
    var maxSeen = 0L
    var abandoned = 0
    while (true) {
        delay(pollMs)
        val staging = stagingOf(path) ?: continue
        val size = staging.bytes()
        val file = staging.stagingFile() ?: continue
        if (announced == null) {
            if (emit(HydrationEvent.StreamReady(path, handleId, file.toString(), totalOf(path)))) {
                announced = file
                maxSeen = size
                abandoned = staging.attemptsAbandoned
            }
            continue
        }
        val restarted = staging.attemptsAbandoned != abandoned || (size in 1 until maxSeen)
        val moved = file != announced && file != staging.path // the provider's own move to the mount's name is not a move
        if (maxSeen > 0 && (restarted || moved)) throw StreamRestartedException("the download of $path started over after ${maxSeen} bytes were visible")
        if (moved && Files.exists(file) && emit(HydrationEvent.StreamReady(path, handleId, file.toString(), totalOf(path)))) announced = file
        if (file == staging.path) announced = file
        abandoned = staging.attemptsAbandoned
        if (size > maxSeen) maxSeen = size
    }
}
