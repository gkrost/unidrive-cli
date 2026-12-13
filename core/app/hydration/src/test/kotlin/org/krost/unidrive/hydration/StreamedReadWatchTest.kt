package org.krost.unidrive.hydration

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #1407 review of the streamed `open_read`: each poll is one look at the download's staging (one listing at most, and the file,
 * its length and the drop count from the same look), and the readers of one download share their looks instead of each listing
 * the cache folder.
 */
class StreamedReadWatchTest {
    private val dir: Path = createTempDirectory("streamed-read-watch")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    // A download whose provider has not opened its staging file yet: every look that finds no file lists the folder.
    private fun download() = StagedDownload(dir.resolve(HydrationStaging.stagingName("big.bin")))

    private fun TestScope.listings(readers: Int): Int {
        val download = download()
        val watchers = List(readers) { n -> launch { watchStreamedRead("/big.bin", "h$n", { download }, { 0L }, { true }) } }
        advanceTimeBy(40 * STREAM_POLL_MS)
        runCurrent()
        watchers.forEach { it.cancel() }
        return download.folderListings
    }

    @Test
    fun `a streamed read looks at the staging folder at most once per poll`() = runTest {
        assertEquals(40, listings(1), "40 polls, one look each")
    }

    @Test
    fun `readers of one download do not multiply its folder listings`() = runTest {
        val one = listings(1)
        val four = listings(4)
        // Each reader's first look is its own (a look another reader took earlier may be stale); after that they share.
        assertTrue(four <= one + 3, "one reader listed $one times, four readers $four times")
    }

    @Test
    fun `a drop after the watcher stopped still fails the check before the read completes`() = runTest {
        val download = download()
        val file = dir.resolve(download.path.fileName.toString() + ".unidrive-tmp")
        Files.write(file, "0123".toByteArray())
        val read = StreamedRead()
        val ready = mutableListOf<HydrationEvent>()
        download.countingDrops {
            val watcher = launch { watchStreamedRead("/big.bin", "h1", { download }, { 10L }, { ready += it; true }, read = read) }
            advanceTimeBy(100)
            assertEquals(1, ready.size, "$ready")
            // The retry the writer signals, then the download ends: the watcher is cancelled before any poll saw it.
            Files.write(file, "abcd".toByteArray())
            org.krost.unidrive.http.StagingDrops.dropped(download.path)
            watcher.cancel()
        }

        val e = runCatching { read.checkUnchanged("/big.bin") }.exceptionOrNull()
        assertTrue(e is StreamRestartedException, "the read must not complete ok: $e")
    }

    @Test
    fun `a read whose download dropped nothing passes the check`() = runTest {
        val download = download()
        Files.write(dir.resolve(download.path.fileName.toString() + ".unidrive-tmp"), "0123".toByteArray())
        val read = StreamedRead()
        download.countingDrops {
            val watcher = launch { watchStreamedRead("/big.bin", "h1", { download }, { 10L }, { true }, read = read) }
            advanceTimeBy(100)
            watcher.cancel()
        }
        read.checkUnchanged("/big.bin")
    }

    @Test
    fun `an abandoned attempt is a drop only when it held bytes`() {
        val download = download()
        download.bytes()
        download.attemptAbandoned()
        assertEquals(0L, download.generation, "a stall before the first byte: nothing a client could have read")

        Files.write(dir.resolve(download.path.fileName.toString() + ".unidrive-tmp"), ByteArray(5))
        download.bytes()
        download.attemptAbandoned()
        assertEquals(1L, download.generation)
    }
}
