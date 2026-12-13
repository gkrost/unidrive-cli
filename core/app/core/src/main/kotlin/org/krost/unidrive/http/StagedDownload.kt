package org.krost.unidrive.http

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.krost.unidrive.FrozenNames
import org.krost.unidrive.RemoteIncompleteDownloadException
import org.krost.unidrive.io.Os
import org.krost.unidrive.io.ensureDirectory
import org.krost.unidrive.io.stagingSiblingName
import org.krost.unidrive.io.withLocalIoRetry
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat

// The body arrives in chunks of a few KiB; they are gathered here so the file takes one write per 512 KiB, not one per chunk (#1407).
private const val STAGED_DOWNLOAD_BUFFER_BYTES = 512 * 1024

// The oldest gathered byte is written once a chunk arrives this much later. The stall watchdog sees a download's progress in its
// file (60 s at the least), and a line of 8 KiB/s fills 512 KiB in 64 s: a slow but live body would look stalled (#1509).
internal const val PENDING_MAX_AGE_NANOS = 1_000_000_000L
private const val STAGING_SUFFIX = FrozenNames.STAGING_SUFFIX

/**
 * Streams a download body into a staging file next to [destination] and moves it over [destination] in one atomic step,
 * so a failure at any point leaves the previous [destination] as it was and no staging file behind (the
 * counterpart of [streamingFileBody] for downloads).
 *
 * [declaredBytes] is the length the other side promised (the response's Content-Length); null or negative: unknown, no
 * check. A body of another length is refused before the move with [RemoteIncompleteDownloadException], the typed failure
 * Internxt raises for a stored object of another size than declared: the sync engine quarantines the row instead of
 * retrying it, and hydration reports it as `remote_incomplete` with the numbers (`DownloadFailures`,
 * `RemoteIncompleteMemory`), never as `not_found`. Only a body that ENDS cleanly at another length is that: a body that
 * is cut off by a failure (a connection reset; the channel's `closedCause`) propagates that failure unchanged, so the
 * transfer is retried like any other failed one instead of being quarantined. The message names [what]
 * ("Dropbox download of '/f.txt'").
 *
 * Returns the number of bytes written.
 */
suspend fun writeStagedDownload(
    channel: ByteReadChannel,
    destination: Path,
    declaredBytes: Long?,
    what: String,
): Long = writeStagedDownload(channel, destination, declaredBytes, what, StagedDownloadSteps())

/**
 * What a staged download brought: the [bytes] written, their [sha256] (lower-case hex; null unless the call hashed them), and the [stagedSize] and
 * [stagedMtimeMillis] the finished file had when it was moved into place (the stats a [org.krost.unidrive.DownloadReceipt] names,
 * so a reader can tell the file it holds is the one that was hashed).
 */
class StagedDownloadResult(
    val bytes: Long,
    val sha256: String?,
    val stagedSize: Long,
    val stagedMtimeMillis: Long,
)

/**
 * [writeStagedDownload] that also computes the SHA-256 of the body as it is written (#1406): a provider whose rows carry no
 * content hash of the plaintext (an S3 object of several parts) no longer needs a second read of the whole file to hash it.
 */
suspend fun writeStagedDownloadHashing(
    channel: ByteReadChannel,
    destination: Path,
    declaredBytes: Long?,
    what: String,
): StagedDownloadResult =
    stageDownload(channel, destination, declaredBytes, what, StagedDownloadSteps(), MessageDigest.getInstance("SHA-256"))

/**
 * The steps of [writeStagedDownload] that touch the disk, replaceable so a test can hold the destination locked for a
 * moment (which Java's own file opens cannot do on Windows) and see that the data was forced to disk before the move.
 *
 * The finished staging file reaches the disk (`force(false)`: the data, not the metadata) before it is moved over the
 * destination, so a power loss cannot leave the destination with its new name and a zero-filled body. The move is
 * retried while another process holds the destination for a moment (antivirus, the indexer; `withLocalIoRetry`): the
 * download is complete by then and must not be thrown away for a lock that clears.
 */
internal class StagedDownloadSteps(
    val force: (FileChannel) -> Unit = { it.force(false) },
    val move: (Path, Path) -> Unit = { from, to ->
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
    val windows: Boolean = Os.isWindows(),
    val delayMs: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    val nanoTime: () -> Long = System::nanoTime,
    val io: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
    val attributes: (Path) -> BasicFileAttributes = { Files.readAttributes(it, BasicFileAttributes::class.java) },
)

internal suspend fun writeStagedDownload(
    channel: ByteReadChannel,
    destination: Path,
    declaredBytes: Long?,
    what: String,
    steps: StagedDownloadSteps,
): Long = stageDownload(channel, destination, declaredBytes, what, steps, null).bytes

@Suppress("TooGenericExceptionCaught") // whatever fails (an Error too), the staging file goes and the failure is rethrown unchanged
internal suspend fun stageDownload(
    channel: ByteReadChannel,
    destination: Path,
    declaredBytes: Long?,
    what: String,
    steps: StagedDownloadSteps,
    digest: MessageDigest?,
): StagedDownloadResult =
    withContext(steps.io) {
        // gkrost/unidrive-cli#1207: only when missing (createDirectories on an existing folder throws and catches an
        // exception inside the JDK, and every download after the first into a folder paid for it).
        ensureDirectory(destination.parent)
        // A name near the 255-byte component limit cannot take the suffix, so it is staged short. The random part keeps
        // overlapping downloads into one destination (a cancelled one still draining, hydration racing sync) from sharing
        // a staging file; the suffix stays last so sweepers matching *.unidrive-tmp still find leftovers.
        val staging =
            destination.parent.resolve(
                stagingSiblingName(destination.fileName.toString(), ".${java.util.UUID.randomUUID()}$STAGING_SUFFIX"),
            )
        try {
            val written =
                FileChannel.open(staging, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { out ->
                    val buf = ByteArray(STAGED_DOWNLOAD_BUFFER_BYTES)
                    var n = 0L
                    var filled = 0
                    var pendingSince = 0L
                    fun drain() {
                        digest?.update(buf, 0, filled)
                        val bytes = ByteBuffer.wrap(buf, 0, filled)
                        while (bytes.hasRemaining()) out.write(bytes)
                        n += filled
                        filled = 0
                    }
                    while (true) {
                        val r = channel.readAvailable(buf, filled, buf.size - filled)
                        if (r <= 0) break
                        val now = steps.nanoTime()
                        if (filled == 0) pendingSince = now
                        filled += r
                        if (filled == buf.size || now - pendingSince >= PENDING_MAX_AGE_NANOS) drain()
                    }
                    if (filled > 0) drain()
                    // Only a body that is complete is worth the flush; a failed one is deleted below.
                    steps.force(out)
                    n
                }
            // Ktor's readAvailable answers -1 for a channel that the engine closed with a failure (a connection reset in
            // the middle of the body), exactly as for a clean end: the failure is only in closedCause. It is rethrown
            // as what it is, so a dropped transfer is not mistaken for a stored object of another length.
            channel.closedCause?.let { throw it }
            if (declaredBytes != null && declaredBytes >= 0L && written != declaredBytes) {
                throw RemoteIncompleteDownloadException(
                    "Truncated $what: got $written of $declaredBytes bytes",
                    storedBytes = written,
                    declaredBytes = declaredBytes,
                )
            }
            // The stats of the finished file name the digest, so only a hashing download reads them, in one call, before the move
            // (the move keeps them, and nothing else holds this name). The plain download's result is only its byte count.
            val stats = digest?.let { steps.attributes(staging) }
            withLocalIoRetry(delayMs = steps.delayMs, windows = steps.windows) { steps.move(staging, destination) }
            StagedDownloadResult(written, digest?.let { HexFormat.of().formatHex(it.digest()) }, stats?.size() ?: 0L, stats?.lastModifiedTime()?.toMillis() ?: 0L)
        } catch (e: Throwable) {
            val held = runCatching { Files.size(staging) > 0L }.getOrDefault(false)
            // A cleanup that fails (the same scanner holds the staging file) must not replace the failure that matters.
            runCatching { Files.deleteIfExists(staging) }.exceptionOrNull()?.let(e::addSuppressed)
            // #1407: a streamed read may hold bytes of this attempt; the retry writes another file.
            if (held) StagingDrops.dropped(destination)
            throw e
        }
    }
