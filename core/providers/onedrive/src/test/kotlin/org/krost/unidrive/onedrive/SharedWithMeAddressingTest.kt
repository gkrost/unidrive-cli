package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CapabilityResult
import org.krost.unidrive.PermanentDownloadFailureException
import org.krost.unidrive.PermanentUploadFailureException
import org.krost.unidrive.ProviderException
import org.krost.unidrive.SharedItemReadOnlyException
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/**
 * A shared-with-me item lives in another user's drive: every call that takes its id must address it as
 * `/drives/{remoteItem.parentReference.driveId}/items/{remoteItem.id}`, never as `/me/drive/items/{id}`.
 * Driven by the two id shapes a stored `shared:` row carries (Consumer and Business; the listing that wrote them is
 * retired, #1247) and a mock transport; no account, no network.
 */
class SharedWithMeAddressingTest {
    private data class Shape(
        val name: String,
        val fileDriveId: String,
        val fileItemId: String,
        val fileSize: Long,
        val fileHash: String,
        val folderDriveId: String,
        val folderItemId: String,
    )

    private val shapes =
        listOf(
            Shape(
                "consumer",
                "c0ffee0123456789",
                "C0FFEE0123456789!1042",
                52428800,
                "cXVpY2t4b3JoYXNoMTIzNDU=",
                "d00d00d00d00d00d",
                "D00D00D00D00D00D!77",
            ),
            Shape(
                "business",
                "b!Tq3m-8XkZr9PLwq1Ef2g_dHs0aBcDeFgHiJkLmNoPqRsTuVwXyZ012345678",
                "01Z6X7Y8W9V0U1T2S3R4Q5P6O7N8M9L0",
                83011,
                "QnVzaW5lc3NRdWlja1hvcjEyMw==",
                "b!Zk9_3pQrStUvWx-YzAbCdEfGhIjKlMnOpQrStUvWxYz987654321",
                "01A1B2C3D4E5F6G7H8I9J0K1L2M3N4O5",
            ),
        )

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val tempDirs = mutableListOf<Path>()
    private val providers = mutableListOf<OneDriveProvider>()

    @AfterTest
    fun cleanUp() {
        providers.forEach { it.close() }
        tempDirs.forEach { dir -> runCatching { Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { it.toFile().delete() } } } }
    }

    private class Recorded(
        val method: HttpMethod,
        val path: String,
        val body: String,
        val headers: Map<String, String>,
    ) {
        override fun toString() = "$method $path"
    }

    private fun decodedPath(request: HttpRequestData): String = URLDecoder.decode(request.url.encodedPath, Charsets.UTF_8)

    private fun bodyOf(request: HttpRequestData): String =
        when (val content = request.body) {
            is OutgoingContent.ByteArrayContent -> content.bytes().toString(Charsets.UTF_8)
            else -> ""
        }

    private fun tempDir(): Path = TestScratch.directory("ud-shared-addressing").also { tempDirs.add(it) }

    private fun providerWith(engine: MockEngine): OneDriveProvider {
        val config = OneDriveConfig(tokenPath = tempDir())
        val service = GraphApiService(config = config, httpClient = HttpClient(engine), tokenProvider = { _, _ -> "test-token" })
        val provider = OneDriveProvider(config, graphApi = service)
        providers += provider
        return provider
    }

    /** The id a stored `shared:` row of [shape] carries. */
    private fun storedFileId(shape: Shape): String = SharedItemRef(shape.fileDriveId, shape.fileItemId).id

    @Test
    fun `download of a shared item is addressed in the remote drive and never in the own drive`() =
        runTest {
            for (shape in shapes) {
                val id = storedFileId(shape)
                val requests = mutableListOf<Recorded>()
                val engine =
                    MockEngine { request ->
                        val path = decodedPath(request)
                        requests += Recorded(request.method, path, "", emptyMap())
                        when {
                            path == "/v1.0/drives/${shape.fileDriveId}/items/${shape.fileItemId}" ->
                                respond(
                                    """{"id":"${shape.fileItemId}","name":"f.bin","size":5,"file":{"mimeType":"application/octet-stream"},""" +
                                        """"@microsoft.graph.downloadUrl":"https://cdn.example/dl"}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            request.url.host == "cdn.example" ->
                                respond("hello", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "5"))
                            else -> respond("""{"error":{"code":"itemNotFound"}}""", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }
                val provider = providerWith(engine)
                val dest = tempDir().resolve("out.bin")

                val bytes = provider.downloadById(id, "/Shared/f.bin", dest)

                assertEquals(5, bytes, shape.name)
                assertEquals("hello", Files.readString(dest), shape.name)
                assertTrue(requests.none { it.path.contains("/me/drive") }, "${shape.name}: requests were $requests")
            }
        }

    @Test
    fun `a shared item's download receipt names the bytes it read, as the listing of that item does`() =
        runTest {
            for (shape in shapes) {
                val id = storedFileId(shape)
                val engine =
                    MockEngine { request ->
                        when {
                            decodedPath(request) == "/v1.0/drives/${shape.fileDriveId}/items/${shape.fileItemId}" ->
                                respond(
                                    """{"id":"${shape.fileItemId}","name":"f.bin","size":5,"file":{"mimeType":"application/octet-stream",""" +
                                        """"hashes":{"quickXorHash":"${shape.fileHash}"}},"@microsoft.graph.downloadUrl":"https://cdn.example/dl"}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )
                            request.url.host == "cdn.example" ->
                                respond("hello", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "5"))
                            else -> respond("""{"error":{"code":"itemNotFound"}}""", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }

                val receipt = providerWith(engine).downloadByIdWithHash(id, "/Shared/f.bin", tempDir().resolve("out.bin"))

                assertEquals("quickxor:${shape.fileHash}|5", receipt.contentId, shape.name)
            }
        }

    @Test
    fun `download falls back to the content endpoint of the remote drive`() =
        runTest {
            val shape = shapes[1]
            val id = storedFileId(shape)
            val requests = mutableListOf<Recorded>()
            val engine =
                MockEngine { request ->
                    val path = decodedPath(request)
                    requests += Recorded(request.method, path, "", emptyMap())
                    when (path) {
                        "/v1.0/drives/${shape.fileDriveId}/items/${shape.fileItemId}" ->
                            respond("""{"id":"${shape.fileItemId}","name":"f.bin","size":5,"file":{}}""", HttpStatusCode.OK, jsonHeaders)
                        "/v1.0/drives/${shape.fileDriveId}/items/${shape.fileItemId}/content" ->
                            respond("hello", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "5"))
                        else -> respond("{}", HttpStatusCode.NotFound, jsonHeaders)
                    }
                }
            val provider = providerWith(engine)
            val dest = tempDir().resolve("out.bin")

            provider.downloadById(id, "/Shared/f.bin", dest)

            assertEquals("hello", Files.readString(dest))
            assertTrue(requests.any { it.path.endsWith("/content") }, "requests were $requests")
            assertTrue(requests.none { it.path.contains("/me/drive") }, "requests were $requests")
        }

    @Test
    fun `download of a shared item that is gone is a permanent failure`() =
        runTest {
            val shape = shapes[0]
            val id = storedFileId(shape)
            val engine =
                MockEngine { respond("""{"error":{"code":"itemNotFound","message":"gone"}}""", HttpStatusCode.NotFound, jsonHeaders) }
            val provider = providerWith(engine)

            assertFailsWith<PermanentDownloadFailureException> {
                provider.downloadById(id, "/Shared/f.bin", tempDir().resolve("out.bin"))
            }
        }

    @Test
    fun `delete by id of a shared item is addressed in the remote drive`() =
        runTest {
            for (shape in shapes) {
                val id = storedFileId(shape)
                val requests = mutableListOf<Recorded>()
                val engine =
                    MockEngine { request ->
                        requests += Recorded(request.method, decodedPath(request), "", emptyMap())
                        respond("", HttpStatusCode.NoContent)
                    }
                val provider = providerWith(engine)

                provider.deleteById(id, "/Shared/f.bin")

                assertEquals(listOf("DELETE /v1.0/drives/${shape.fileDriveId}/items/${shape.fileItemId}"), requests.map { it.toString() }, shape.name)
            }
        }

    @Test
    fun `verifyItemExists reads a shared item from the remote drive`() =
        runTest {
            for (shape in shapes) {
                val id = storedFileId(shape)
                val seen = mutableListOf<String>()
                var status = HttpStatusCode.OK
                val engine =
                    MockEngine { request ->
                        seen += decodedPath(request)
                        respond("""{"id":"${shape.fileItemId}","name":"f.bin","size":5}""", status, jsonHeaders)
                    }
                val provider = providerWith(engine)

                assertEquals(CapabilityResult.Success(true), provider.verifyItemExists(id), shape.name)
                status = HttpStatusCode.NotFound
                assertEquals(CapabilityResult.Success(false), provider.verifyItemExists(id), shape.name)

                assertEquals(List(2) { "/v1.0/drives/${shape.fileDriveId}/items/${shape.fileItemId}" }, seen, shape.name)
            }
        }

    @Test
    fun `a shared item is renamed in place by id and keeps its shared id`() =
        runTest {
            for (shape in shapes) {
                val id = storedFileId(shape)
                val requests = mutableListOf<Recorded>()
                val engine =
                    MockEngine { request ->
                        requests += Recorded(request.method, decodedPath(request), bodyOf(request), emptyMap())
                        respond(
                            """{"id":"${shape.fileItemId}","name":"renamed.bin","size":5,"eTag":"e1","file":{}}""",
                            HttpStatusCode.OK,
                            jsonHeaders,
                        )
                    }
                val provider = providerWith(engine)

                val moved = provider.moveById(id, "/Shared/f.bin", "/Shared/renamed.bin")

                val patch = requests.single { it.method.value == "PATCH" }
                assertEquals("/v1.0/drives/${shape.fileDriveId}/items/${shape.fileItemId}", patch.path, shape.name)
                assertTrue(patch.body.contains("\"name\":\"renamed.bin\""), patch.body)
                assertFalse(patch.body.contains("parentReference"), "a rename must not re-parent: ${patch.body}")
                assertTrue(requests.none { it.path.contains("/me/drive") }, "${shape.name}: requests were $requests")
                assertEquals(id, moved.id, shape.name)
                assertEquals("/Shared/renamed.bin", moved.path, shape.name)
            }
        }

    @Test
    fun `a shared item is not moved out of its folder into the own drive`() =
        runTest {
            val shape = shapes[0]
            val id = storedFileId(shape)
            val requests = mutableListOf<Recorded>()
            val engine =
                MockEngine { request ->
                    requests += Recorded(request.method, decodedPath(request), "", emptyMap())
                    respond("""{"id":"x","name":"f.bin","size":5,"eTag":"e1"}""", HttpStatusCode.OK, jsonHeaders)
                }
            val provider = providerWith(engine)

            assertFailsWith<ProviderException> { provider.moveById(id, "/Shared/f.bin", "/Docs/f.bin") }

            assertTrue(requests.none { it.method.value == "PATCH" }, "requests were $requests")
        }

    // gkrost/universal-drive-core#1588: the engine no longer sees the other drive's state (#1527), so an upload through a stored
    // shared id is refused before any request, with a stable token; nothing is written to someone else's drive.
    @Test
    fun `an update of a shared file is refused with shared_item_read_only before any request`() =
        runTest {
            for (shape in shapes) {
                val id = storedFileId(shape)
                for ((name, size) in listOf("small.bin" to 5, "big.bin" to 4 * 1024 * 1024 + 1)) {
                    val requests = mutableListOf<Recorded>()
                    val engine =
                        MockEngine { request ->
                            requests += Recorded(request.method, decodedPath(request), "", emptyMap())
                            respond("""{"id":"${shape.fileItemId}","name":"$name","size":1,"eTag":"e1","file":{}}""", HttpStatusCode.OK, jsonHeaders)
                        }
                    val provider = providerWith(engine)
                    val local = tempDir().resolve(name).also { Files.write(it, ByteArray(size)) }

                    val refused = assertFailsWith<SharedItemReadOnlyException>("${shape.name} $name") { provider.upload(local, "/Shared/$name", existingRemoteId = id) }

                    assertEquals("shared_item_read_only", refused.message, "${shape.name} $name")
                    assertEquals(SharedItemReadOnlyException.REASON, "shared_item_read_only")
                    val permanent: PermanentUploadFailureException = refused // permanent: no retry ladder
                    assertEquals("shared_item_read_only", permanent.message)
                    assertTrue(requests.isEmpty(), "${shape.name} $name: requests were $requests")
                    assertEquals(size.toLong(), Files.size(local), "the local file is left as it is")
                }
            }
        }

    @Test
    fun `a shared id of the earlier single-part shape is refused as read-only too, without a request`() =
        runTest {
            val requests = mutableListOf<Recorded>()
            val provider = providerWith(MockEngine { request -> requests += Recorded(request.method, decodedPath(request), "", emptyMap()); respond("{}", HttpStatusCode.OK, jsonHeaders) })
            val local = tempDir().resolve("f.bin").also { Files.write(it, "world".toByteArray()) }

            assertFailsWith<SharedItemReadOnlyException> { provider.upload(local, "/Shared/f.bin", existingRemoteId = "shared:LEGACYID") }

            assertTrue(requests.isEmpty(), "requests were $requests")
        }

    @Test
    fun `a plain update of the same shape still uploads in the own drive`() =
        runTest {
            val requests = mutableListOf<Recorded>()
            val engine =
                MockEngine { request ->
                    requests += Recorded(request.method, decodedPath(request), "", emptyMap())
                    respond("""{"id":"ITEM1","name":"f.bin","size":5,"eTag":"etag-now","file":{}}""", HttpStatusCode.OK, jsonHeaders)
                }
            val provider = providerWith(engine)
            val local = tempDir().resolve("f.bin").also { Files.write(it, "world".toByteArray()) }

            val uploaded = provider.upload(local, "/Docs/f.bin", existingRemoteId = "ITEM1")

            assertEquals("ITEM1", uploaded.id)
            assertTrue(requests.any { it.method == HttpMethod.Put }, "requests were $requests")
            assertTrue(requests.none { it.path.contains("/drives/") }, "requests were $requests")
        }

    @Test
    fun `a shared id from an earlier listing names no drive and is refused without a request`() =
        runTest {
            val requests = mutableListOf<Recorded>()
            val engine =
                MockEngine { request ->
                    requests += Recorded(request.method, decodedPath(request), "", emptyMap())
                    respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            val provider = providerWith(engine)

            assertFailsWith<PermanentDownloadFailureException> {
                provider.downloadById("shared:LEGACYID", "/Shared/f.bin", tempDir().resolve("out.bin"))
            }
            assertEquals(CapabilityResult.Success(false), provider.verifyItemExists("shared:LEGACYID"))
            assertTrue(requests.isEmpty(), "requests were $requests")
        }

    @Test
    fun `requests to another drive are named in the request metrics`() {
        assertEquals(
            "GET /v1.0/drives/{id}/items/{id}/content",
            GraphEndpoints.classifier.classify("GET", "graph.microsoft.com", "/v1.0/drives/b!Tq3m-8Xk/items/01Z6X7/content"),
        )
    }
}
