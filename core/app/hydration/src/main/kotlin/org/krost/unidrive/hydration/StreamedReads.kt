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
 * beside the wait for the download. It also holds what the read named: the download and its drop count at that moment, which
 * [checkUnchanged] compares before the read completes, whether or not a poll saw the drop.
 */
internal class StreamedRead : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<StreamedRead>

    @Volatile private var named: StagedDownload? = null

    @Volatile private var generation = 0L

    // The first stream_ready: what the client may read from here on was written at [generation] or later.
    internal fun announced(
        staging: StagedDownload,
        generation: Long,
    ) {
        if (named != null) return
        this.generation = generation
        named = staging
    }

    /**
     * Throws [StreamRestartedException] when the download this read named a file of dropped bytes since (a writer emptied or
     * replaced the file, the watchdog abandoned an attempt that held bytes): the client may hold bytes the new attempt does not.
     */
    fun checkUnchanged(path: String) {
        val staging = named ?: return
        if (staging.generation != generation) throw StreamRestartedException("the download of $path dropped bytes after its staging file was named")
    }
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
 * for the download ended); [read] keeps what was named for the check before the read completes ([StreamedRead.checkUnchanged]).
 *
 * Each poll is one [StagedDownload.Snapshot]: the file, its length and the drop count describe the same look, and the readers of
 * one download share their looks. "Started over", as a poll sees it: the file is shorter than it was seen (emptied included: the
 * writer reset it in place), or the bytes now live in another provider file. The move of the provider's file to the mount's own
 * name at the end of an attempt is not a restart. A file that changed before any byte was seen is not one either: `stream_ready`
 * is sent again, and the latest one is the one to read. What no poll sees (a file emptied and refilled between two polls, an
 * abandoned attempt) the drop count catches when the read completes.
 */
internal suspend fun watchStreamedRead(
    path: String,
    handleId: String,
    stagingOf: (String) -> StagedDownload?,
    totalOf: (String) -> Long,
    emit: (HydrationEvent) -> Boolean,
    pollMs: Long = STREAM_POLL_MS,
    read: StreamedRead = StreamedRead(),
) {
    var announced: Path? = null
    var maxSeen = 0L
    var last: StagedDownload.Snapshot? = null
    while (true) {
        delay(pollMs)
        val staging = stagingOf(path) ?: continue
        val look = staging.snapshot(last).also { last = it }
        val file = look.file ?: continue
        if (announced == null) {
            if (emit(HydrationEvent.StreamReady(path, handleId, file.toString(), totalOf(path)))) {
                announced = file
                maxSeen = look.bytes
                read.announced(staging, look.generation)
            }
            continue
        }
        val moved = file != announced && file != staging.path // the provider's own move to the mount's name is not a move
        if (look.bytes < maxSeen || (maxSeen > 0 && moved)) throw StreamRestartedException("the download of $path started over after ${maxSeen} bytes were visible")
        if (moved && Files.exists(file) && emit(HydrationEvent.StreamReady(path, handleId, file.toString(), totalOf(path)))) announced = file
        if (file == staging.path) announced = file
        if (look.bytes > maxSeen) maxSeen = look.bytes
    }
}
