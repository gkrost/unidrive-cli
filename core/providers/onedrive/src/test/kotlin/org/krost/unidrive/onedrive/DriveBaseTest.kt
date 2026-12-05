package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#30: the drive every request addresses is one value, [GraphApiService.driveBase], still `/me/drive`.
 * No behaviour changes today; the test sets another base and checks that nothing the service sends still says `/me/drive`,
 * because a literal that was missed would silently talk to the wrong drive once a drive id exists.
 */
class DriveBaseTest {
    private val json = headersOf("Content-Type", "application/json")
    private val seen = mutableListOf<Pair<String, String>>()

    private fun bodyOf(content: Any): String =
        when (content) {
            is TextContent -> content.text
            is ByteArrayContent -> String(content.bytes())
            else -> ""
        }

    private fun service(drivePath: String): GraphApiService =
        GraphApiService(
            config = OneDriveConfig(tokenPath = TestScratch.directory("ud-drive-base"), drivePath = drivePath),
            httpClient =
                HttpClient(
                    MockEngine { request ->
                        seen += request.url.encodedPath to bodyOf(request.body)
                        // One answer that decodes as a drive, an item, a page of items, a delta and a socket endpoint alike.
                        respond(
                            """{"id":"item-1","name":"a.txt","size":1,"file":{},"driveType":"personal","value":[],""" +
                                """"@odata.deltaLink":"https://graph.microsoft.com/v1.0/drives/other/root/delta?token=t",""" +
                                """"notificationUrl":"https://socket.example/io?t=1","url":"https://example/u"}""",
                            HttpStatusCode.OK,
                            json,
                        )
                    },
                ),
            tokenProvider = { _, _ -> "test-token" },
        )

    // Every call that addresses the drive, each in its own runCatching: only the requests it sends are looked at.
    private suspend fun exercise(api: GraphApiService) {
        suspend fun attempt(block: suspend () -> Unit) {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        attempt { api.getDrive() }
        attempt { api.getQuota() }
        attempt { api.getItemByPath("/") }
        attempt { api.getItemByPath("/docs/a.txt") }
        attempt { api.getItemById("item-1") }
        attempt { api.listChildren("/") }
        attempt { api.listChildren("/docs") }
        attempt { api.getDelta() }
        attempt { api.getDelta(fromLatest = true) }
        attempt { api.uploadSimple("/docs/a.txt", 1, { setBody("x") }) }
        attempt { api.createFolder("new", null) }
        attempt { api.createFolder("new", "/docs") }
        attempt { api.deleteItem("item-1") }
        attempt { api.createSharingLink("/docs/a.txt") }
        attempt { api.listPermissions("/docs/a.txt") }
        attempt { api.deletePermission("/docs/a.txt", "perm-1") }
        attempt { api.listSharedWithMe() }
        attempt { api.createSubscription("https://hook.example/n", "2030-01-01T00:00:00Z") }
        attempt { api.getSocketIoEndpoint() }
        attempt { restoreOneDriveTrashItem(api, "item-1") }
    }

    @Test
    fun `with another drive base no request of the service still says the default drive`() =
        runTest {
            val api = service("/drives/TEST")
            try {
                exercise(api)
            } finally {
                api.close()
            }

            assertTrue(seen.size >= 20, "the calls reached the engine: ${seen.size}")
            val stale = seen.filter { (path, body) -> "/me/drive" in path || "/me/drive" in body }
            assertEquals(emptyList(), stale, "a request that kept the literal /me/drive")
            // Graph documents these two for the default drive only; they need a rule of their own once a drive id exists.
            val defaultDriveOnly = setOf("/v1.0/drives/TEST/sharedWithMe", "/v1.0/drives/TEST/root/subscriptions/socketIo")
            val outside =
                seen.map { it.first }.filterNot {
                    it.startsWith("/v1.0/drives/TEST") || it.startsWith("/v1.0/subscriptions")
                }
            assertEquals(emptyList(), outside, "every drive request is under the one base")
            assertTrue(defaultDriveOnly.all { path -> seen.any { it.first == path } }, "the default-drive-only calls are still sent under the base")
        }

    @Test
    fun `the default base is the personal drive`() {
        assertEquals("/me/drive", OneDriveConfig.DRIVE_PATH)
        assertEquals("https://graph.microsoft.com/v1.0/me/drive", service(OneDriveConfig.DRIVE_PATH).use { it.driveBase })
    }

    @Test
    fun `only the config names the literal drive path in code`() {
        val folder: Path = Path.of("src/main/kotlin/org/krost/unidrive/onedrive")
        val files =
            Files.walk(folder).use { all ->
                all.filter { it.toString().endsWith(".kt") }.toList().filter { file ->
                    Files.readAllLines(file).any { line ->
                        val code = line.trimStart()
                        "/me/drive" in code && !code.startsWith("*") && !code.startsWith("//") && !code.startsWith("/*")
                    }
                }
            }
        assertEquals(listOf("OneDriveConfig.kt"), files.map { it.fileName.toString() })
    }
}
