package org.krost.unidrive.internxt

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.http.HttpRetryBudget
import org.krost.unidrive.internxt.model.InternxtCredentials
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `INTERNXT_BRIDGE_URL` test seam: the same seam as `INTERNXT_API_URL` (issue #22), for the bridge host. The
 * bridge serves the shard sessions, the file info and the upload finish; pointed at a loopback stack, UniDrive can be
 * driven end to end against a self-hosted, Internxt-compatible backend without one request leaving the machine.
 *
 * Invariants, one named test each. If one of these tests is removed or loosened, the invariant silently regresses:
 *  1. `bridge seam accepts only loopback http` — https, a non-loopback host and garbage are refused, so live traffic
 *     is never sent to an address the seam did not name.
 *  2. `bridge seam unset keeps the public host` — the default is byte-identical to the constant that was hardcoded.
 *  3. `bridge seam host is classified as api` — per-endpoint request stats keep working on the seam.
 *  4. `seams set no request targets internxt` — with both seams set, the Drive API and the bridge calls go to the
 *     loopback hosts and nothing addresses internxt.com.
 */
class InternxtBridgeUrlSeamTest {
    // --- 1. validation: what is accepted, what is refused ---

    @Test
    fun `bridge seam accepts loopback http urls and stays the constant when unset`() {
        assertEquals("http://127.0.0.1:36382", InternxtConfig.resolveBridgeBaseUrl("http://127.0.0.1:36382"))
        assertEquals("http://127.0.0.1:36382", InternxtConfig.resolveBridgeBaseUrl(" http://127.0.0.1:36382/ "), "a trailing slash is dropped")
        assertEquals("http://localhost:9", InternxtConfig.resolveBridgeBaseUrl("http://localhost:9"))
        assertEquals("http://[::1]:36382", InternxtConfig.resolveBridgeBaseUrl("http://[::1]:36382"))
        assertEquals(InternxtConfig.BRIDGE_BASE_URL, InternxtConfig.resolveBridgeBaseUrl(null))
        assertEquals(InternxtConfig.BRIDGE_BASE_URL, InternxtConfig.resolveBridgeBaseUrl("   "))
        assertNull(InternxtConfig.bridgeSeamLoopbackHost(null))
        assertEquals(
            InternxtConfig.BRIDGE_BASE_URL,
            InternxtConfig(credentialProtector = null).bridgeBaseUrl,
            "with the env var unset the config carries the constant",
        )
    }

    @Test
    fun `bridge seam accepts only loopback http and refuses the rest with a message naming the variable`() {
        for (bad in listOf("https://127.0.0.1:36382", "http://api.internxt.com", "http://192.168.1.10:36382", "not a url", "127.0.0.1:36382")) {
            val ex = assertFailsWith<IllegalStateException>("\"$bad\" must be refused") {
                InternxtConfig.resolveBridgeBaseUrl(bad)
            }
            assertTrue(ex.message!!.contains("INTERNXT_BRIDGE_URL"), "the message must name the variable: ${ex.message}")
            assertTrue(ex.message!!.contains("http://127.0.0.1"), "the message must name the accepted form: ${ex.message}")
        }
    }

    @Test
    fun `bridge seam host is derived with brackets stripped`() {
        assertEquals("127.0.0.1", InternxtConfig.bridgeSeamLoopbackHost("http://127.0.0.1:36382"))
        assertEquals("localhost", InternxtConfig.bridgeSeamLoopbackHost("http://localhost:9"))
        assertEquals("::1", InternxtConfig.bridgeSeamLoopbackHost("http://[::1]:36382"))
    }

    // --- 2. the bridge calls use the seam base, and the constant when it is unset ---

    @Test
    fun `api service sends the bridge seam base url on the file info call`() =
        runTest {
            val seen = mutableListOf<HttpRequestData>()
            val service = service(seen, InternxtConfig(credentialProtector = null, bridgeBaseUrl = "http://127.0.0.1:36382"))

            assertEquals("bucket-1", service.getBridgeFileInfo(bucket = "bucket-1", fileId = "file-1").bucket)
            service.close()

            assertEquals(
                "http://127.0.0.1:36382/buckets/bucket-1/files/file-1/info",
                seen.single().url.toString(),
                "the bridge call must go to the seam's base",
            )
        }

    @Test
    fun `bridge seam unset keeps the public host`() =
        runTest {
            val seen = mutableListOf<HttpRequestData>()
            val service = service(seen, InternxtConfig(credentialProtector = null))

            service.getBridgeFileInfo(bucket = "bucket-1", fileId = "file-1")
            service.close()

            assertEquals("https://api.internxt.com/buckets/bucket-1/files/file-1/info", seen.single().url.toString())
        }

    // --- 3. the metrics classifier knows the seam's requests ---

    @Test
    fun `bridge seam host is classified as api by path`() {
        val classifier = InternxtEndpoints.classifierFor(seamHost = null, bridgeSeamHost = "127.0.0.1")
        assertEquals("GET /buckets/{id}/files/{id}/info", classifier.classify("GET", "127.0.0.1", "/buckets/bucket-1/files/file-1/info"))
        assertEquals("POST /v2/buckets/{id}/files/start", classifier.classify("POST", "127.0.0.1", "/v2/buckets/bucket-1/files/start"))
    }

    @Test
    fun `classifier without the bridge seam keeps loopback bridge requests external`() {
        val classifier = InternxtEndpoints.classifierFor(seamHost = null)
        assertEquals("GET external", classifier.classify("GET", "127.0.0.1", "/buckets/bucket-1/files/file-1/info"))
    }

    // --- 4. with both seams set, nothing addresses internxt.com ---

    @Test
    fun `seams set no request targets internxt`() =
        runTest {
            val seen = mutableListOf<HttpRequestData>()
            val service =
                service(
                    seen,
                    InternxtConfig(
                        credentialProtector = null,
                        apiBaseUrl = "http://127.0.0.1:36004/api",
                        bridgeBaseUrl = "http://127.0.0.1:36382",
                    ),
                )

            assertEquals(emptyList<org.krost.unidrive.internxt.model.InternxtFolder>(), service.listFolders())
            assertEquals(emptyList<org.krost.unidrive.internxt.model.InternxtFile>(), service.listFiles())
            service.getBridgeFileInfo(bucket = "bucket-1", fileId = "file-1")
            service.close()

            val urls = seen.map { it.url.toString().substringBefore('?') }
            assertEquals(
                listOf(
                    "http://127.0.0.1:36004/api/folders",
                    "http://127.0.0.1:36004/api/files",
                    "http://127.0.0.1:36382/buckets/bucket-1/files/file-1/info",
                ),
                urls,
                "every request goes to a seam host",
            )
            assertTrue(urls.none { it.contains("internxt.com") }, "no request may address internxt.com: $urls")
        }

    private fun service(
        seen: MutableList<HttpRequestData>,
        config: InternxtConfig,
    ): InternxtApiService {
        val engine =
            MockEngine { request ->
                seen += request
                respond(
                    content = if (request.url.encodedPath.endsWith("/info")) """{"bucket":"bucket-1","id":"file-1","index":"00"}""" else "[]",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        return InternxtApiService(
            config,
            credentialsProvider = { _, _ ->
                InternxtCredentials(
                    jwt = "test-jwt",
                    mnemonic = "test-mnemonic",
                    rootFolderId = "test-root",
                    email = "test@example.invalid",
                    bridgeUser = "test@example.invalid",
                    bridgeUserId = "test-user-1",
                )
            },
            driveBudget = HttpRetryBudget(maxConcurrency = 2, minSpacingMs = 0, stormSpacingMs = 0),
            bridgeBudget = HttpRetryBudget(maxConcurrency = 4, minSpacingMs = 0, stormSpacingMs = 0),
            httpClient = HttpClient(engine),
        )
    }
}
