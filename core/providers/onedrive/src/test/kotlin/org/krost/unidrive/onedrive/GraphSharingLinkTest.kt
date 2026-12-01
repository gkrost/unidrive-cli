package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#12: Graph dedupes sharing links itself. Two `createLink` calls with the same type, scope and
 * password answer the same link (checked live on 2026-12-01: five calls left one anonymous and one password link).
 * So [GraphApiService.createSharingLink] lists no permissions first: it POSTs every time and returns the link Graph
 * answers, whatever that is.
 */
class GraphSharingLinkTest {
    private val json = headersOf("Content-Type", "application/json")
    private val requests = mutableListOf<Pair<String, String>>()

    private fun service(linkUrlFor: (call: Int) -> String): GraphApiService {
        val config = OneDriveConfig(tokenPath = TestScratch.directory("ud-share-link"))
        var calls = 0
        return GraphApiService(
            config = config,
            httpClient = HttpClient(MockEngine { request ->
                requests += request.method.value to request.url.encodedPath
                when {
                    request.url.encodedPath.endsWith(":/a.txt") ->
                        respond("""{"id":"item-1","name":"a.txt","size":1,"file":{}}""", HttpStatusCode.OK, json)
                    request.url.encodedPath.endsWith("/items/item-1/createLink") ->
                        respond("""{"id":"perm-1","link":{"webUrl":"${linkUrlFor(++calls)}","type":"view","scope":"anonymous"}}""", HttpStatusCode.OK, json)
                    else -> respond("""{"error":{"code":"unexpected","message":"${request.url.encodedPath}"}}""", HttpStatusCode.NotFound, json)
                }
            }),
            tokenProvider = { _, _ -> "test-token" },
        )
    }

    private suspend fun withService(linkUrlFor: (call: Int) -> String, block: suspend (GraphApiService) -> Unit) {
        val service = service(linkUrlFor)
        try {
            block(service)
        } finally {
            service.close()
        }
    }

    @Test
    fun `sharing twice POSTs createLink twice and returns the same link Graph answers both times`() = runTest {
        val url = "https://1drv.ms/i/s!ExampleLink"
        withService({ url }) { service ->
            assertEquals(url, service.createSharingLink("/a.txt", expiryHours = 24))
            assertEquals(url, service.createSharingLink("/a.txt", expiryHours = 24))
        }
        assertEquals(
            listOf(
                "GET" to "/v1.0/me/drive/root:/a.txt",
                "POST" to "/v1.0/me/drive/items/item-1/createLink",
                "GET" to "/v1.0/me/drive/root:/a.txt",
                "POST" to "/v1.0/me/drive/items/item-1/createLink",
            ),
            requests,
        )
    }

    @Test
    fun `the link is not cached, a different answer from Graph is returned as answered`() = runTest {
        withService({ call -> "https://1drv.ms/i/s!ExampleLink$call" }) { service ->
            assertEquals("https://1drv.ms/i/s!ExampleLink1", service.createSharingLink("/a.txt", expiryHours = 24))
            assertEquals("https://1drv.ms/i/s!ExampleLink2", service.createSharingLink("/a.txt", expiryHours = 24))
        }
    }

    @Test
    fun `no permission is ever listed to find an existing link`() = runTest {
        withService({ "https://1drv.ms/i/s!ExampleLink" }) { service ->
            repeat(3) { service.createSharingLink("/a.txt", expiryHours = 24) }
        }
        assertTrue(requests.none { it.second.contains("/permissions") }, requests.toString())
    }
}
