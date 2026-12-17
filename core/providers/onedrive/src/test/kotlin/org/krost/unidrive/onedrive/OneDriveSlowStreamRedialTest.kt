package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.QuickXorHash
import org.krost.unidrive.http.ResumableStaging
import org.krost.unidrive.http.SlowStreamPolicy
import org.krost.unidrive.http.StagingDrops
import org.krost.unidrive.testing.TestScratch
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * #1415 R2: a OneDrive download whose stream stays far below the profile's usual rate is closed and asked again from the
 * bytes on disk (`Range: bytes=N-`), at most [SlowStreamPolicy.maxRedials] times, and only when the profile turned it on and
 * enough history exists. The fake CDN serves a slow body (1 KiB every 10 ms, about 100 KB/s) or a fast one (all at once); the
 * profile's history is seeded at 100 MB/s, so the floor (25 %) is 25 MB/s and a window is 200 ms.
 */
class OneDriveSlowStreamRedialTest {
    private val itemId = "item-slow"
    private val cdnUrl = "https://fake-cdn.sharepoint.com/dl/item-slow"
    private val content = ByteArray(256 * 1024) { ((it * 7 + it / 13) % 251).toByte() }

    private val contentRequests = CopyOnWriteArrayList<String?>() // the Range header of each content GET (null: none)
    private val partialAtRequest = CopyOnWriteArrayList<Pair<Long, Long?>>() // (partial file size, recorded bytes) as each content GET arrives
    private lateinit var dir: Path
    private lateinit var destination: Path

    // What the fake CDN does with the n-th content request (0-based).
    private var onContent: suspend MockRequestHandleScope.(Int, Int) -> HttpResponseData = { _, from -> slow(from) }

    @AfterTest
    fun tearDown() {
        if (this::dir.isInitialized) dir.toFile().deleteRecursively()
    }

    private val partial: Path get() = destination.resolveSibling(destination.fileName.toString() + ResumableStaging.PARTIAL_SUFFIX)
    private val sidecar: Path get() = destination.resolveSibling(destination.fileName.toString() + ResumableStaging.SIDECAR_SUFFIX)

    private fun recordedBytes(): Long? =
        runCatching { Properties().apply { Files.newBufferedReader(sidecar).use { load(it) } }.getProperty("bytes")?.toLong() }.getOrNull()

    private fun headers(
        from: Int,
        status: HttpStatusCode,
    ) = headersOf(
        *listOfNotNull(
            HttpHeaders.ContentType to listOf("application/octet-stream"),
            HttpHeaders.ContentLength to listOf((content.size - from).toString()),
            (HttpHeaders.ContentRange to listOf("bytes $from-${content.size - 1}/${content.size}")).takeIf { status == HttpStatusCode.PartialContent },
        ).toTypedArray(),
    )

    private fun statusFor(from: Int) = if (from > 0) HttpStatusCode.PartialContent else HttpStatusCode.OK

    /** The rest of the object from [from], 1 KiB every 10 ms, until the client hangs up. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun MockRequestHandleScope.slow(from: Int): HttpResponseData {
        val body: ByteReadChannel =
            GlobalScope
                .writer(autoFlush = true) {
                    var at = from
                    while (at < content.size) {
                        val n = minOf(SLOW_CHUNK, content.size - at)
                        channel.writeFully(content, at, at + n)
                        at += n
                        delay(SLOW_PAUSE_MS)
                    }
                }.channel
        return respond(body, statusFor(from), headers(from, statusFor(from)))
    }

    private fun MockRequestHandleScope.fast(from: Int): HttpResponseData = respond(content.copyOfRange(from, content.size), statusFor(from), headers(from, statusFor(from)))

    /** A connection the server reset before a byte of its body: the transport flake the download loop retries with a back-off. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun MockRequestHandleScope.reset(from: Int): HttpResponseData =
        respond(GlobalScope.writer(autoFlush = true) { channel.cancel(IOException("connection reset")) }.channel, statusFor(from), headers(from, statusFor(from)))

    private fun itemJson(): String =
        """{"id":"$itemId","name":"big.bin","size":${content.size},"eTag":"etag-A","@microsoft.graph.downloadUrl":"$cdnUrl",""" +
            """"file":{"hashes":{"quickXorHash":"${QuickXorHash.of(content.inputStream())}"}}}"""

    private fun newService(
        policy: SlowStreamPolicy = testPolicy(),
        seededRates: Int = 3,
    ): GraphApiService {
        dir = TestScratch.directory("od-slow-redial")
        destination = dir.resolve("big.bin")
        val engine =
            MockEngine { request: HttpRequestData ->
                if (request.url.toString() == cdnUrl) {
                    val n = contentRequests.size
                    val range = request.headers[HttpHeaders.Range]
                    contentRequests += range
                    partialAtRequest += (runCatching { Files.size(partial) }.getOrDefault(-1L) to recordedBytes())
                    val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                    this.onContent(n, from)
                } else {
                    respond(itemJson(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        val config = OneDriveConfig(tokenPath = dir.resolve("token"), slowStreamRedial = policy)
        return GraphApiService(config = config, httpClient = HttpClient(engine), tokenProvider = { _, _ -> "test-token" }).also { service ->
            repeat(seededRates) { service.slowStreams.rates.record(SEEDED_RATE) }
        }
    }

    private fun testPolicy(enabled: Boolean = true) =
        SlowStreamPolicy(enabled = enabled, windowMs = WINDOW_MS, minObjectBytes = 0L, minSampleBytes = 0L)

    private fun rangeStart(range: String?): Long = requireNotNull(range) { "no Range" }.removePrefix("bytes=").removeSuffix("-").toLong()

    @Test
    fun `a slow stream is re-dialled once from the flushed length and the second, fast one finishes the download`() =
        runTest(timeout = 60.seconds) {
            onContent = { n, from -> if (n == 0) slow(from) else fast(from) }
            val service = newService()

            val bytes = service.downloadFile(itemId, destination)

            assertEquals(content.size.toLong(), bytes)
            assertContentEquals(content, Files.readAllBytes(destination), "the resumed result passed the size and quickXorHash checks")
            assertEquals(2, contentRequests.size, "one slow connection, one re-dial: $contentRequests")
            assertNull(contentRequests[0])
            val from = rangeStart(contentRequests[1])
            assertTrue(contentRequests[1]!!.endsWith("-"), "an open-ended range: ${contentRequests[1]}")
            val (fileSize, recorded) = partialAtRequest[1]
            assertTrue(from > 0L, "the slow stream brought bytes before it was cut: $from")
            assertEquals(fileSize, from, "the re-dial asks from the length the partial file holds")
            assertEquals(recorded, from, "and that length is the recorded (forced) prefix")
            service.close()
        }

    @Test
    fun `a stream that is slow on every connection stops re-dialling after the bound and finishes slowly`() =
        runTest(timeout = 60.seconds) {
            val service = newService()

            service.downloadFile(itemId, destination)

            assertContentEquals(content, Files.readAllBytes(destination))
            assertEquals(1 + SlowStreamPolicy.DEFAULT_MAX_REDIALS, contentRequests.size, "the first connection and three re-dials, no more: $contentRequests")
            val starts = contentRequests.drop(1).map(::rangeStart)
            assertEquals(starts.sorted(), starts, "each re-dial continues where the last one stopped: $starts")
            assertTrue(starts.zipWithNext().all { (a, b) -> b > a }, "every connection brought bytes: $starts")
            service.close()
        }

    /** A re-dial is not a flake: after three of them a transport failure still has the download's flake retries. */
    @Test
    fun `re-dials leave the download its flake retries`() =
        runTest(timeout = 60.seconds) {
            onContent = { n, from ->
                when (n) {
                    in 0..2 -> slow(from) // three slow connections: the bound
                    3, 4 -> reset(from)
                    else -> fast(from)
                }
            }
            val service = newService()

            service.downloadFile(itemId, destination)

            assertContentEquals(content, Files.readAllBytes(destination))
            assertEquals(6, contentRequests.size, "three slow connections, two resets that were retried, then the rest: $contentRequests")
            service.close()
        }

    @Test
    fun `with the key off a slow stream is never re-dialled`() =
        runTest(timeout = 60.seconds) {
            val service = newService(policy = testPolicy(enabled = false))

            service.downloadFile(itemId, destination)

            assertContentEquals(content, Files.readAllBytes(destination))
            assertEquals(listOf<String?>(null), contentRequests.toList(), "one connection, however slow")
            service.close()
        }

    @Test
    fun `with too little history there is no floor`() =
        runTest(timeout = 60.seconds) {
            val service = newService(seededRates = 2)

            service.downloadFile(itemId, destination)

            assertContentEquals(content, Files.readAllBytes(destination))
            assertEquals(listOf<String?>(null), contentRequests.toList(), "two streams of history are not enough for a floor")
            service.close()
        }

    /** After a refused Range every request asks from zero, so a re-dial of that body would only start over: it is not re-dialled. */
    @Test
    fun `a refused Range on the re-dial falls back to the whole object as before, and that body is not re-dialled either`() =
        runTest(timeout = 60.seconds) {
            onContent = { n, from ->
                when (n) {
                    0 -> slow(from)
                    1 -> respond("", HttpStatusCode.RequestedRangeNotSatisfiable)
                    else -> slow(from) // slow as well: a re-dial would throw the object away and start over again
                }
            }
            val service = newService()

            service.downloadFile(itemId, destination)

            assertContentEquals(content, Files.readAllBytes(destination))
            assertEquals(3, contentRequests.size, "slow, re-dial refused, whole object to its slow end: $contentRequests")
            assertTrue(rangeStart(contentRequests[1]) > 0L)
            assertNull(contentRequests[2], "after the 416 the next request carries no Range")
            assertEquals(listOf("big.bin"), Files.list(dir).use { s -> s.map { it.fileName.toString() }.sorted().toList() }, "no partial left")
            service.close()
        }

    /**
     * What ends a streamed read (#1514) `version_changed`: a writer's drop of the staging file, a file that got shorter than a poll
     * saw it, or the bytes moving to another file. Across a re-dial none of them happens: the partial only grows, in place.
     */
    @Test
    fun `a re-dial keeps the staging file a growing prefix, so a streamed read sees no restart`() =
        runTest(timeout = 60.seconds) {
            onContent = { n, from -> if (n == 0) slow(from) else fast(from) }
            val service = newService()
            val drops = AtomicInteger()
            val onDropped = { drops.incrementAndGet(); Unit }
            StagingDrops.watch(destination, onDropped)
            val sizes = CopyOnWriteArrayList<Long>()
            val polling = AtomicBoolean(true)
            val poller =
                Thread {
                    while (polling.get()) {
                        // The partial is moved over the destination at the end: from then on the reader reads the destination.
                        val seen = runCatching { Files.size(partial) }.getOrNull() ?: runCatching { Files.size(destination) }.getOrNull()
                        if (seen != null) sizes += seen
                        Thread.sleep(2)
                    }
                }.apply { start() }
            try {
                service.downloadFile(itemId, destination)
            } finally {
                polling.set(false)
                poller.join()
                StagingDrops.unwatch(destination, onDropped)
            }

            assertEquals(2, contentRequests.size, "the download did re-dial: $contentRequests")
            assertEquals(0, drops.get(), "no writer dropped bytes of the staging file")
            assertTrue(sizes.zipWithNext().all { (a, b) -> b >= a }, "the staging file never got shorter: ${sizes.distinct()}")
            assertContentEquals(content, Files.readAllBytes(destination))
            service.close()
        }

    @Test
    fun `completed downloads feed the history the floor is taken from`() =
        runTest(timeout = 60.seconds) {
            onContent = { _, from -> fast(from) }
            val service = newService(seededRates = 0)

            repeat(3) {
                service.downloadFile(itemId, destination)
                Files.delete(destination)
            }

            assertEquals(3, service.slowStreams.rates.size, "each completed stream left its rate")
            service.close()
        }

    /** A connection the floor ended says nothing about the line: its rate must not pull the median down and disarm the floor. */
    @Test
    fun `a connection that was re-dialled leaves no rate in the history`() =
        runTest(timeout = 60.seconds) {
            onContent = { n, from -> if (n == 0) slow(from) else fast(from) }
            val service = newService(seededRates = 3)

            service.downloadFile(itemId, destination)

            assertEquals(2, contentRequests.size, "the download did re-dial: $contentRequests")
            assertEquals(4, service.slowStreams.rates.size, "the three seeded rates and the one connection that finished; the slow one left nothing")
            service.close()
        }

    @Test
    fun `the profile key turns the re-dial on and refuses what is not a boolean`() {
        assertEquals(false, SlowStreamPolicy.resolve(null).enabled)
        assertEquals(false, SlowStreamPolicy.resolve(" ").enabled)
        assertEquals(false, SlowStreamPolicy.resolve("false").enabled)
        assertEquals(SlowStreamPolicy(enabled = true), SlowStreamPolicy.resolve("true"))
        val tokenDir = TestScratch.directory("od-slow-redial-key")
        try {
            val factory = OneDriveProviderFactory()
            factory.create(mapOf(SlowStreamPolicy.KEY to "true"), tokenDir).close()
            val refused = runCatching { factory.create(mapOf(SlowStreamPolicy.KEY to "yes"), tokenDir) }.exceptionOrNull()
            assertTrue(refused is IllegalArgumentException && SlowStreamPolicy.KEY in refused.message.orEmpty(), "refused naming the key: $refused")
        } finally {
            tokenDir.toFile().deleteRecursively()
        }
    }

    private companion object {
        const val WINDOW_MS = 200L
        const val SLOW_CHUNK = 1024
        const val SLOW_PAUSE_MS = 10L
        const val SEEDED_RATE = 100e6
    }
}
