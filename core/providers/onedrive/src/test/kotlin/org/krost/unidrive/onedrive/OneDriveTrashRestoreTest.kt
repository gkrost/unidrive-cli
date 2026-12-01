package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.Capability
import org.krost.unidrive.TrashRestoreOutcome
import org.krost.unidrive.restoreTrashItem
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#664: a restore from the OneDrive recycle bin is `POST /me/drive/items/{id}/restore` with no
 * `parentReference` and no `name` (the original place, never another), for a OneDrive Personal drive only. The Graph answers
 * are scripted on a MockEngine; nothing here reaches the real Graph.
 */
class OneDriveTrashRestoreTest {
    private lateinit var tmp: Path
    private val requests = CopyOnWriteArrayList<HttpRequestData>()
    private val bodies = CopyOnWriteArrayList<String>()
    private var driveType = "personal"
    private var restoreStatus = HttpStatusCode.OK
    private var restoreBody =
        """{"id":"item-1","name":"report.docx","parentReference":{"id":"p1","path":"/drive/root:/My%20Docs"},"file":{"mimeType":"x"}}"""

    @BeforeTest
    fun setUp() {
        tmp = TestScratch.directory("od-trash-restore")
    }

    @AfterTest
    fun tearDown() {
        tmp.toFile().deleteRecursively()
    }

    private fun provider(): OneDriveProvider {
        val engine =
            MockEngine { request ->
                requests += request
                val json = headersOf(HttpHeaders.ContentType, "application/json")
                when {
                    request.method == HttpMethod.Get && request.url.encodedPath.endsWith("/me/drive") ->
                        respond("""{"id":"d1","driveType":"$driveType"}""", HttpStatusCode.OK, json)
                    request.method == HttpMethod.Post && request.url.encodedPath.endsWith("/restore") -> {
                        bodies += (request.body as? TextContent)?.text.orEmpty()
                        respond(restoreBody, restoreStatus, json)
                    }
                    else -> error("unexpected request: ${request.method.value} ${request.url.encodedPath}")
                }
            }
        val config = OneDriveConfig(tokenPath = tmp.resolve("token"))
        val api = GraphApiService(config = config, httpClient = HttpClient(engine), tokenProvider = { _, _ -> "test-token" })
        return OneDriveProvider(config, graphApi = api)
    }

    private fun restores() = requests.filter { it.method == HttpMethod.Post }

    @Test
    fun `a restore puts the item back where it was and names the path`() =
        runTest {
            val outcome = restoreTrashItem(provider(), "item-1")

            assertEquals(TrashRestoreOutcome.Restored("/My Docs/report.docx"), outcome)
            assertEquals("/v1.0/me/drive/items/item-1/restore", restores().single().url.encodedPath)
        }

    @Test
    fun `the restore names neither a parent nor a name so Graph restores to the original place`() =
        runTest {
            restoreTrashItem(provider(), "item-1")

            val body = bodies.single()
            assertTrue("parentReference" !in body && "name" !in body, "the body is empty: $body")
        }

    @Test
    fun `an item restored to the drive root is at the root`() =
        runTest {
            restoreBody = """{"id":"item-1","name":"top.txt","parentReference":{"id":"r","path":"/drive/root:"}}"""

            assertEquals(TrashRestoreOutcome.Restored("/top.txt"), restoreTrashItem(provider(), "item-1"))
        }

    @Test
    fun `an answer that cannot be read still reports the restore, without a path`() =
        runTest {
            restoreBody = "not json"

            assertEquals(TrashRestoreOutcome.Restored(null), restoreTrashItem(provider(), "item-1"))
        }

    @Test
    fun `a name taken in the original folder is name_taken`() =
        runTest {
            restoreStatus = HttpStatusCode.Conflict
            restoreBody = """{"error":{"code":"nameAlreadyExists","message":"The specified name is already in use"}}"""

            assertEquals(TrashRestoreOutcome.NameTaken, restoreTrashItem(provider(), "item-1"))
        }

    @Test
    fun `a 409 with no code is still a taken name`() =
        runTest {
            restoreStatus = HttpStatusCode.Conflict
            restoreBody = "{}"

            assertEquals(TrashRestoreOutcome.NameTaken, restoreTrashItem(provider(), "item-1"))
        }

    @Test
    fun `an item that is not in the recycle bin is not_in_trash`() =
        runTest {
            restoreStatus = HttpStatusCode.NotFound
            restoreBody = """{"error":{"code":"itemNotFound","message":"The resource could not be found."}}"""

            assertEquals(TrashRestoreOutcome.NotInTrash, restoreTrashItem(provider(), "item-1"))
        }

    @Test
    fun `an answer that says the parent is gone is parent_gone`() =
        runTest {
            restoreStatus = HttpStatusCode.NotFound
            restoreBody = """{"error":{"code":"parentNotFound","message":"The parent item could not be found."}}"""

            assertEquals(TrashRestoreOutcome.ParentGone, restoreTrashItem(provider(), "item-1"))
        }

    @Test
    fun `an access_denied answer that mentions the parent stays a provider error, not parent_gone`() =
        runTest {
            restoreStatus = HttpStatusCode.Forbidden
            restoreBody = """{"error":{"code":"accessDenied","message":"Access to the parent folder was denied."}}"""

            val failure = assertFailsWith<GraphApiException> { restoreTrashItem(provider(), "item-1") }

            assertEquals(403, failure.statusCode)
        }

    @Test
    fun `a drive that is not OneDrive Personal is unsupported and the restore is not sent`() =
        runTest {
            for (type in listOf("business", "documentLibrary")) {
                requests.clear()
                driveType = type

                assertEquals(TrashRestoreOutcome.Unsupported, restoreTrashItem(provider(), "item-1"), type)
                assertTrue(restores().isEmpty(), "$type: no restore was sent")
            }
        }

    @Test
    fun `an item of another user's drive is unsupported without a request`() =
        runTest {
            val shared = SharedItemRef("drive-9", "item-9").id

            assertEquals(TrashRestoreOutcome.Unsupported, restoreTrashItem(provider(), shared))
            assertTrue(requests.isEmpty(), "nothing was sent for a shared id")
        }

    @Test
    fun `another failure is thrown with its status, not mapped to an outcome`() =
        runTest {
            restoreStatus = HttpStatusCode.InternalServerError
            restoreBody = "boom"

            val failure = assertFailsWith<GraphApiException> { restoreTrashItem(provider(), "item-1") }

            assertEquals(500, failure.statusCode)
        }

    @Test
    fun `the provider declares the restore but no listing of the trash`() {
        val capabilities = provider().capabilities()

        assertTrue(Capability.RemoteTrashRestore in capabilities)
        assertTrue(Capability.RemoteTrash !in capabilities, "Graph lists no recycle bin, so none is declared")
        assertNull(requests.firstOrNull(), "declaring a capability asks Graph nothing")
    }
}
