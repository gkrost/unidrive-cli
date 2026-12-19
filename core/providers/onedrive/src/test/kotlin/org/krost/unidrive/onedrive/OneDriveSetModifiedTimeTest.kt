package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.Capability
import org.krost.unidrive.CapabilityResult
import org.krost.unidrive.CloudItem
import org.krost.unidrive.RemoteConflictException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #968: a time set after the upload reaches OneDrive. Graph keeps the client's times in the item's `fileSystemInfo` facet,
 * which one PATCH by id changes without the bytes. The PATCH carries the recorded eTag as `If-Match`, so a time change never
 * lands on (and never adopts) a version the engine has not seen: Graph's 412 is a conflict. The item answered is the one the
 * PATCH answers, which the next delta delivers.
 */
class OneDriveSetModifiedTimeTest {
    private val time = Instant.parse("2020-05-06T07:08:09Z")

    private class Seen(val method: String, val path: String, val ifMatch: String?, val body: String)

    private fun provider(
        seen: MutableList<Seen>,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): OneDriveProvider {
        val engine =
            MockEngine { request ->
                seen += Seen(request.method.value, request.url.encodedPath, request.headers[HttpHeaders.IfMatch], request.body.toByteArray().decodeToString())
                if (status != HttpStatusCode.OK) {
                    respond("""{"error":{"code":"preconditionFailed","message":"etag mismatch"}}""", status, headersOf(HttpHeaders.ContentType, "application/json"))
                } else {
                    respond(
                        """
                        {"id":"item-1","name":"a.txt","size":5,"eTag":"etag-after","lastModifiedDateTime":"2026-12-18T10:00:00Z",
                         "fileSystemInfo":{"lastModifiedDateTime":"2020-05-06T07:08:09Z"},
                         "file":{"mimeType":"text/plain","hashes":{"quickXorHash":"qx"}},"parentReference":{"path":"/drive/root:/docs"}}
                        """.trimIndent(),
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            }
        return OneDriveProvider(graphApi = GraphApiService(config = OneDriveConfig(), httpClient = HttpClient(engine), tokenProvider = { _, _ -> "test-token" }))
    }

    @Test
    fun `the provider declares the capability`() {
        assertTrue(Capability.SetModifiedTime in provider(mutableListOf()).capabilities())
    }

    @Test
    fun `one PATCH by id sets fileSystemInfo's time, guarded by the recorded eTag`() =
        runTest {
            val seen = mutableListOf<Seen>()

            val answer = provider(seen).setModifiedTime("item-1", "/docs/a.txt", time, ifMatch = "etag-before")

            val item = assertIs<CapabilityResult.Success<CloudItem>>(answer).value
            val patch = seen.single()
            assertEquals("PATCH", patch.method)
            assertTrue(patch.path.endsWith("/items/item-1"), patch.path)
            assertEquals("etag-before", patch.ifMatch)
            val sent = Json.parseToJsonElement(patch.body).jsonObject.getValue("fileSystemInfo").jsonObject
            assertEquals(setOf("lastModifiedDateTime"), sent.keys, "only the modification time is sent")
            assertEquals(time, Instant.parse(sent.getValue("lastModifiedDateTime").jsonPrimitive.content))
            // The item as Graph now reports it: fileSystemInfo's time, the new eTag, the content hash unchanged.
            assertEquals(time, item.modified)
            assertEquals("etag-after", item.version)
            assertEquals("qx", item.hash)
            assertEquals("/docs/a.txt", item.path)
        }

    @Test
    fun `a 412 is a conflict`() =
        runTest {
            assertFailsWith<RemoteConflictException> {
                provider(mutableListOf(), HttpStatusCode.PreconditionFailed).setModifiedTime("item-1", "/docs/a.txt", time, ifMatch = "etag-old")
            }
        }
}
