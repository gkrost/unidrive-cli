package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.Source
import org.krost.unidrive.QuickXorHash
import org.krost.unidrive.http.DownloadRates
import org.krost.unidrive.http.SlowStreamPolicy
import org.krost.unidrive.http.SlowStreams
import org.krost.unidrive.http.StreamGauge
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #1415 R2 with downloads in parallel: streams that share the line are measured per line (each stream's rate times the streams
 * open beside it), so healthy parallel streams at a share of the solo rate are not re-dialled, and one far below its share is.
 *
 * The fake CDN has one "line" with a clock of its own, which is also the clock of the profile's [SlowStreams]. The bodies on it
 * take 8 KiB chunks in strict turns, each turn one tick of the clock, and a body takes its next turn only after its download's
 * gauge counted the chunk before: the clock moves in lockstep with what the readers took, so the streams split the line exactly
 * whatever the machine's load or the client's read-ahead (a real-time line, and then a line paced by the bodies alone, made
 * these tests depend on the load). The history is seeded at 1.5 times the line's solo rate: each of four streams then gets a
 * sixth of the median, which a floor per stream (25 %) re-dials and a floor per line (4 x a sixth) does not.
 */
class OneDriveSlowStreamParallelTest {
    private val ids = listOf("item-a", "item-b", "item-c", "item-d")
    private val contents = ids.mapIndexed { n, _ -> ByteArray(1024 * 1024) { ((it * (7 + n) + it / 13) % 251).toByte() } }
    private val line = Line()
    private val gauges = ConcurrentHashMap<Path, StreamGauge>() // the gauge of each download's current body
    private val requests = CopyOnWriteArrayList<Pair<String, String?>>() // (item id, Range) of each content GET
    private lateinit var dir: Path

    // How the fake CDN serves the n-th content request of [id] from byte [from].
    private var onContent: suspend MockRequestHandleScope.(id: String, n: Int, from: Int) -> HttpResponseData = { id, _, from -> onLine(id, from) }

    @AfterTest
    fun tearDown() {
        if (this::dir.isInitialized) dir.toFile().deleteRecursively()
    }

    /** The shared line: its clock, and the turns of the bodies on it (a body joins when it is answered, leaves when it ends). */
    private class Line {
        val clock = MutableStateFlow(0L)
        private val lock = Any()
        private val members = mutableListOf<Any>()
        private var turn = 0
        private val changes = MutableStateFlow(0L)

        fun join(member: Any) {
            synchronized(lock) { members += member }
            changes.value++
        }

        fun leave(member: Any) {
            synchronized(lock) {
                val at = members.indexOf(member)
                if (at < 0) return
                members.removeAt(at)
                if (at < turn) turn--
                if (turn >= members.size) turn = 0
            }
            changes.value++
        }

        // Waits for [member]'s turn, then moves the clock one tick and the turn to the next member.
        suspend fun take(member: Any) {
            changes.first { synchronized(lock) { members.getOrNull(turn) === member } }
            synchronized(lock) {
                clock.value += TICK_NANOS
                turn = (turn + 1) % members.size
            }
            changes.value++
        }

        suspend fun awaitClock(at: Long) {
            clock.first { it >= at }
        }
    }

    /**
     * A body of [id] from [from]: before each chunk after the first it waits until the download's gauge counted every byte it
     * handed out, then runs [pace] (a turn on the line, a wait on its clock, or nothing).
     */
    @OptIn(InternalAPI::class)
    private inner class PacedBody(
        id: String,
        from: Int,
        private val chunk: Int,
        private val pace: suspend () -> Unit,
        private val onEnd: () -> Unit = {},
    ) : ByteReadChannel {
        private val bytes = content(id)
        private val destination = dir.resolve("$id.bin").toAbsolutePath()
        private val first = from
        private var at = from
        private val buffer = Buffer()

        @Volatile private var cancelled: Throwable? = null

        override val closedCause: Throwable? get() = cancelled
        override val isClosedForRead: Boolean get() = cancelled != null || (at >= bytes.size && buffer.exhausted())
        override val readBuffer: Source get() = buffer

        override suspend fun awaitContent(min: Int): Boolean {
            while (cancelled == null && buffer.size < min && at < bytes.size) {
                if (at > first) awaitCounted((at - first).toLong())
                pace()
                val n = minOf(chunk, bytes.size - at)
                buffer.write(bytes, at, at + n)
                at += n
                if (at >= bytes.size) onEnd()
            }
            return buffer.size >= min
        }

        private suspend fun awaitCounted(handedOut: Long) {
            while (cancelled == null && (gauges[destination]?.bytes ?: 0L) < handedOut) delay(1)
        }

        override fun cancel(cause: Throwable?) {
            if (cancelled == null) cancelled = cause ?: java.io.IOException("cancelled")
            onEnd()
        }
    }

    private fun cdnUrl(id: String) = "https://fake-cdn.sharepoint.com/dl/$id"

    private fun content(id: String) = contents[ids.indexOf(id)]

    private fun MockRequestHandleScope.respondWith(
        id: String,
        from: Int,
        body: ByteReadChannel,
    ): HttpResponseData {
        val size = content(id).size
        val headers =
            listOfNotNull(
                HttpHeaders.ContentType to listOf("application/octet-stream"),
                HttpHeaders.ContentLength to listOf((size - from).toString()),
                (HttpHeaders.ContentRange to listOf("bytes $from-${size - 1}/$size")).takeIf { from > 0 },
            )
        return respond(body, if (from > 0) HttpStatusCode.PartialContent else HttpStatusCode.OK, headersOf(*headers.toTypedArray()))
    }

    // A stream on the line: its turn of 8 KiB per tick, shared with the others on it.
    private fun MockRequestHandleScope.onLine(
        id: String,
        from: Int,
    ): HttpResponseData {
        val member = Any()
        line.join(member)
        return respondWith(id, from, PacedBody(id, from, LINE_CHUNK, { line.take(member) }, { line.leave(member) }))
    }

    // A stream far below its share: 1 KiB every 5 ticks of the line's clock, off the line.
    private fun MockRequestHandleScope.crawling(
        id: String,
        from: Int,
    ): HttpResponseData {
        var next = line.clock.value
        return respondWith(id, from, PacedBody(id, from, CRAWL_CHUNK, { next += CRAWL_TICKS * TICK_NANOS; line.awaitClock(next) }))
    }

    private fun MockRequestHandleScope.whole(
        id: String,
        from: Int,
    ) = respondWith(id, from, PacedBody(id, from, LINE_CHUNK, {}))

    private fun itemJson(id: String): String =
        """{"id":"$id","name":"$id.bin","size":${content(id).size},"eTag":"etag-$id","@microsoft.graph.downloadUrl":"${cdnUrl(id)}",""" +
            """"file":{"hashes":{"quickXorHash":"${QuickXorHash.of(content(id).inputStream())}"}}}"""

    private fun newService(): GraphApiService {
        dir = TestScratch.directory("od-slow-parallel")
        val engine =
            MockEngine { request ->
                val url = request.url.toString()
                val id = ids.first { url.contains(it) }
                if (url == cdnUrl(id)) {
                    val range = request.headers[HttpHeaders.Range]
                    val n = requests.count { it.first == id }
                    requests += id to range
                    this.onContent(id, n, range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0)
                } else {
                    respond(itemJson(id), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        val policy = SlowStreamPolicy(enabled = true, windowMs = WINDOW_MS, minObjectBytes = 0L, minSampleBytes = 0L)
        val config = OneDriveConfig(tokenPath = dir.resolve("token"), slowStreamRedial = policy)
        val history = DownloadRates().apply { repeat(3) { record(SEEDED_MEDIAN) } }
        val slowStreams = SlowStreams(policy, history) { line.clock.value }
        return GraphApiService(config = config, httpClient = HttpClient(engine), slowStreams = slowStreams, tokenProvider = { _, _ -> "test-token" }).also { service ->
            service.onSlowStreamGauge = { destination, gauge -> gauges[destination.toAbsolutePath()] = gauge }
        }
    }

    private fun downloadAll(service: GraphApiService) =
        runBlocking(Dispatchers.IO) {
            withTimeout(120_000) {
                ids.map { id -> async { service.downloadFile(id, dir.resolve("$id.bin")) } }.awaitAll()
            }
        }

    @Test
    fun `four healthy parallel streams at a quarter of the line rate each are not re-dialled`() {
        val service = newService()

        downloadAll(service)

        for (id in ids) assertContentEquals(content(id), Files.readAllBytes(dir.resolve("$id.bin")), id)
        assertEquals(ids.map { it to null }.toSet(), requests.toSet(), "one request per download, no re-dial: $requests")
        assertEquals(0, service.slowStreams.openStreams, "every stream closed its count")
        assertEquals(0, service.slowStreams.rates.size - 3, "streams that ran four-up leave no rate: a four-up rate is not what one stream gets")
        service.close()
    }

    @Test
    fun `one of four parallel streams far below its share is re-dialled`() {
        onContent = { id, n, from ->
            when {
                id != "item-d" -> onLine(id, from)
                n == 0 -> crawling(id, from)
                else -> whole(id, from)
            }
        }
        val service = newService()

        downloadAll(service)

        for (id in ids) assertContentEquals(content(id), Files.readAllBytes(dir.resolve("$id.bin")), id)
        val slow = requests.filter { it.first == "item-d" }.map { it.second }
        assertEquals(2, slow.size, "the crawling stream was re-dialled once: $requests")
        assertTrue(slow[1]!!.startsWith("bytes="), "the re-dial resumes with Range: $slow")
        assertEquals(3, requests.count { it.first != "item-d" }, "the streams on the line kept their one connection: $requests")
        assertEquals(0, service.slowStreams.openStreams)
        service.close()
    }

    private companion object {
        const val WINDOW_MS = 40L
        const val TICK_NANOS = 1_000_000L
        const val LINE_CHUNK = 8 * 1024
        const val CRAWL_CHUNK = 1024
        const val CRAWL_TICKS = 5L
        const val SOLO_LINE_RATE = LINE_CHUNK * 1e9 / TICK_NANOS
        const val SEEDED_MEDIAN = 1.5 * SOLO_LINE_RATE
    }
}
