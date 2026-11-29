package org.krost.unidrive.onedrive

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #1084: a simple (at most 4 MiB) upload streams the file; it is never read whole into one array. */
class OneDriveSimpleUploadStreamTest {
    private lateinit var tmp: Path

    @BeforeTest
    fun setUp() {
        tmp = TestScratch.directory("ud-simple-stream")
    }

    @AfterTest
    fun tearDown() {
        Files.walk(tmp).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }

    private class Put(
        val body: OutgoingContent,
        val bytes: ByteArray,
    )

    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private suspend fun drain(content: OutgoingContent): ByteArray =
        when (content) {
            is OutgoingContent.ByteArrayContent -> content.bytes()
            is OutgoingContent.ReadChannelContent -> content.readFrom().toByteArray()
            is OutgoingContent.WriteChannelContent ->
                coroutineScope {
                    val channel = ByteChannel(autoFlush = true)
                    val job =
                        async(Dispatchers.IO) {
                            try {
                                content.writeTo(channel)
                            } finally {
                                channel.flushAndClose()
                            }
                        }
                    val bytes = channel.toByteArray()
                    job.await()
                    bytes
                }
            else -> error("Unexpected OutgoingContent: ${content.javaClass}")
        }

    // [failFirstWith401]: the first content PUT is answered 401 after its body was consumed, so the send is retried.
    private fun provider(
        puts: MutableList<Put>,
        failFirstWith401: Boolean = false,
    ): OneDriveProvider {
        val engine =
            MockEngine { request ->
                when (request.method) {
                    HttpMethod.Put -> {
                        puts += Put(request.body, drain(request.body))
                        if (failFirstWith401 && puts.size == 1) {
                            respond("{}", HttpStatusCode.Unauthorized, json)
                        } else {
                            respond("""{"id":"item-1","name":"f.bin","size":1}""", HttpStatusCode.Created, json)
                        }
                    }
                    else -> respond("""{"id":"item-1","name":"f.bin","size":1}""", HttpStatusCode.OK, json)
                }
            }
        val api = GraphApiService(config = OneDriveConfig(tokenPath = tmp), engine = engine, tokenProvider = { _, _ -> "test-token" })
        return OneDriveProvider(OneDriveConfig(tokenPath = tmp), graphApi = api)
    }

    private fun file(size: Int): Pair<Path, ByteArray> {
        val data = ByteArray(size) { (it * 31 + 7).toByte() }
        val path = tmp.resolve("f.bin")
        Files.write(path, data)
        return path to data
    }

    private suspend fun upload(
        provider: OneDriveProvider,
        path: Path,
    ) = provider.upload(path, "/f.bin", null, null, null)

    @Test
    fun `a simple upload streams the file instead of reading it whole`() =
        runTest {
            val (path, data) = file(300 * 1024)
            val puts = mutableListOf<Put>()
            upload(provider(puts), path)

            val body = puts.single().body
            assertFalse(body is OutgoingContent.ByteArrayContent, "the body must not be the whole file as one array: ${body.javaClass}")
            assertTrue(body is OutgoingContent.WriteChannelContent || body is OutgoingContent.ReadChannelContent, "streamed: ${body.javaClass}")
            assertContentEquals(data, puts.single().bytes)
        }

    @Test
    fun `a retried simple upload re-sends the full content`() =
        runTest {
            val (path, data) = file(200 * 1024 + 5)
            val puts = mutableListOf<Put>()
            upload(provider(puts, failFirstWith401 = true), path)

            assertEquals(2, puts.size, "the 401 is retried once")
            assertContentEquals(data, puts[0].bytes)
            assertContentEquals(data, puts[1].bytes, "the retry re-opens the file and sends every byte again")
        }

    @Test
    fun `the simple upload sends the right Content-Length`() =
        runTest {
            val (path, data) = file(123_457)
            val puts = mutableListOf<Put>()
            upload(provider(puts), path)

            assertEquals(data.size.toLong(), puts.single().body.contentLength)
        }

    @Test
    fun `a zero byte file is a streamed simple upload with Content-Length 0`() =
        runTest {
            val (path, _) = file(0)
            val puts = mutableListOf<Put>()
            upload(provider(puts), path)

            assertEquals(0L, puts.single().body.contentLength)
            assertEquals(0, puts.single().bytes.size)
        }

    @Test
    fun `a file of exactly 4 MiB still takes the simple path and streams all of it`() =
        runTest {
            val (path, data) = file(4 * 1024 * 1024)
            val puts = mutableListOf<Put>()
            upload(provider(puts), path)

            val put = puts.single()
            assertFalse(put.body is OutgoingContent.ByteArrayContent)
            assertEquals(data.size.toLong(), put.body.contentLength)
            assertContentEquals(data, put.bytes)
        }
}
