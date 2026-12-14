package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CapabilityResult
import org.krost.unidrive.DeltaPage
import org.krost.unidrive.testing.TestScratch
import java.net.URLDecoder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A shortcut added to My files is an item of the user's own drive that carries `remoteItem`; it comes through the plain
 * delta. A shortcut whose facets and size are only on `remoteItem` is a named skip class, not a Personal Vault entry
 * (`include_shared`, which once switched that, is retired: #1247).
 */
class ShortcutItemTest {
    private val tokenDir = TestScratch.directory("onedrive-shortcut")

    @AfterTest
    fun cleanUp() {
        tokenDir.toFile().deleteRecursively()
    }

    private val json = headersOf(HttpHeaders.ContentType, "application/json")
    private val deltaLink = ""","@odata.deltaLink":"https://graph.microsoft.com/v1.0/me/drive/root/delta?token=T"}"""

    private fun shortcut(
        ownId: String,
        name: String,
        topLevel: String,
        remote: String,
    ): String = """{"id":"$ownId","name":"$name","parentReference":{"path":"/drive/root:/Shortcuts"},"remoteItem":$remote$topLevel}"""

    // The facets and the size of the target, where the shared listing carries them too.
    private val remoteFolder = """{"id":"R1","parentReference":{"driveId":"D2"},"folder":{"childCount":3},"size":1234}"""
    private val remoteFile = """{"id":"R2","parentReference":{"driveId":"D2"},"file":{"mimeType":"text/plain"},"size":19121}"""
    private val folderFacets = ""","size":1234,"folder":{"childCount":3}"""
    private val fileFacets = ""","eTag":"e4","size":19121,"file":{"mimeType":"text/plain","hashes":{"quickXorHash":"AAAA"}}"""

    private fun providerWith(
        engine: MockEngine,
        config: OneDriveConfig = OneDriveConfig(),
    ): OneDriveProvider {
        val scratchConfig = config.copy(tokenPath = tokenDir, credentialProtector = null)
        return OneDriveProvider(
            scratchConfig,
            graphApi = GraphApiService(config = scratchConfig, httpClient = HttpClient(engine), tokenProvider = { _, _ -> "test-token" }),
        )
    }

    private fun requestedPath(request: HttpRequestData): String = URLDecoder.decode(request.url.encodedPath, Charsets.UTF_8)

    private fun line(request: HttpRequestData): String = "${request.method.value} ${request.url.host}${requestedPath(request)}"

    @Test
    fun `a folder shortcut with its facets on both levels is listed as a folder of its own`() =
        runTest {
            val engine = MockEngine { respond("""{"value":[${shortcut("S3", "Docs", folderFacets, remoteFolder)}]$deltaLink""", HttpStatusCode.OK, json) }
            val provider = providerWith(engine)

            val item = provider.delta(null, null, null).items.single()

            assertEquals("S3", item.id)
            assertEquals("/Shortcuts/Docs", item.path)
            assertTrue(item.isFolder)
            assertEquals(1234L, item.size)
            assertEquals(0L, provider.skippedEntries().vault)
            provider.close()
        }

    @Test
    fun `a file shortcut with its facets on both levels is listed as a file of its own, with its hash`() =
        runTest {
            val engine = MockEngine { respond("""{"value":[${shortcut("S4", "Roster", fileFacets, remoteFile)}]$deltaLink""", HttpStatusCode.OK, json) }
            val provider = providerWith(engine)

            val item = provider.delta(null, null, null).items.single()

            assertEquals("S4", item.id)
            assertEquals("/Shortcuts/Roster", item.path)
            assertFalse(item.isFolder)
            assertEquals(19121L, item.size)
            assertEquals("AAAA", item.hash)
            assertEquals("text/plain", item.mimeType)
            assertEquals("e4", item.version)
            provider.close()
        }

    @Test
    fun `a remote-only folder is skipped in the delta and the child listing and never asks sharedWithMe`() =
        runTest {
            val folder = shortcut("S1", "Team", "", remoteFolder)
            val engine =
                MockEngine { request ->
                    val body =
                        when {
                            requestedPath(request).endsWith("/delta") -> """{"value":[$folder]$deltaLink"""
                            requestedPath(request).endsWith("/children") -> """{"value":[$folder]}"""
                            else -> error("Unexpected request: ${line(request)}")
                        }
                    respond(body, HttpStatusCode.OK, json)
                }
            val provider = providerWith(engine)
            try {
                assertEquals(emptyList(), provider.delta(null, null, null).items)
                assertTrue(provider.listChildren("/Shortcuts").isEmpty())
                assertEquals(2L, provider.skippedEntries().remoteItem)
                assertEquals(0L, provider.skippedEntries().vault)
            } finally {
                provider.close()
            }
        }

    private val remoteOnlyPage = """{"value":[${shortcut("S1", "Team", "", remoteFolder)},${shortcut("S2", "Plan", "", remoteFile)}]$deltaLink"""

    @Test
    fun `a shortcut whose facets are only on the remote item is skipped and counted under its own class`() =
        runTest {
            val engine = MockEngine { respond(remoteOnlyPage, HttpStatusCode.OK, json) }
            val provider = providerWith(engine)

            val items = provider.delta(null, null, null).items

            assertEquals(emptyList(), items)
            assertEquals(2L, provider.skippedEntries().remoteItem)
            assertEquals(0L, provider.skippedEntries().vault, "a shortcut is not a Personal Vault entry")
            provider.close()
        }

    @Test
    fun `a download of a shortcut reads the item of the own drive and follows its download url`() =
        runTest {
            val requests = mutableListOf<String>()
            val engine =
                MockEngine { request ->
                    requests += line(request)
                    when {
                        request.url.host == "cdn.example" -> respond("hello", HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "5"))
                        else -> respond(METADATA, HttpStatusCode.OK, json)
                    }
                }
            val provider = providerWith(engine)
            val dest = TestScratch.directory("ud-shortcut-item").resolve("out.bin")

            val bytes = provider.downloadById("S4", "/Shortcuts/Roster", dest)

            assertEquals(5L, bytes)
            assertEquals(listOf("GET graph.microsoft.com/v1.0/me/drive/items/S4", "GET cdn.example/dl"), requests)
            provider.close()
        }

    @Test
    fun `the children of a folder shortcut are listed by path in the own drive`() =
        runTest {
            val requests = mutableListOf<String>()
            val engine =
                MockEngine { request ->
                    requests += line(request)
                    respond("""{"value":[]}""", HttpStatusCode.OK, json)
                }
            val provider = providerWith(engine)

            provider.listChildren("/Shortcuts/Docs")

            assertEquals(listOf("GET graph.microsoft.com/v1.0/me/drive/root:/Shortcuts/Docs:/children"), requests)
            provider.close()
        }

    private companion object {
        const val METADATA =
            """{"id":"x","name":"f.bin","size":5,"file":{"mimeType":"application/octet-stream"},"@microsoft.graph.downloadUrl":"https://cdn.example/dl"}"""
    }
}
