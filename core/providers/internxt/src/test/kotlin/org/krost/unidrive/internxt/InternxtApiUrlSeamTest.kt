package org.krost.unidrive.internxt

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.krost.unidrive.http.EndpointClassifier
import org.krost.unidrive.http.HttpRetryBudget
import org.krost.unidrive.internxt.model.InternxtCredentials
import org.krost.unidrive.internxt.model.InternxtFile
import org.krost.unidrive.internxt.model.InternxtFolder
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The `INTERNXT_API_URL` test seam (issue #22): the env var points the whole Internxt Drive API — the auth calls, the
 * listings, the per-folder walks — at a local fault proxy, so a live check can fail the service on demand. Accepted is
 * only a plain http URL on a loopback host; anything else fails the process instead of sending live traffic elsewhere.
 *
 * Invariants, one named test each:
 *  1. Only loopback http is accepted, and unset behaves byte-identical to before (the constant).
 *  2. Anything else (https, a non-loopback host, garbage) is refused with a message naming the variable and the form.
 *  3. The overridden base is the one the auth calls use.
 *  4. The overridden base is the one the listings use.
 *  5. Requests to the seam's loopback host are still classified as the API, by path.
 */
class InternxtApiUrlSeamTest {
    // --- 1. validation: what is accepted ---

    @Test
    fun `seam accepts loopback http urls and stays the constant when unset`() {
        assertEquals("http://127.0.0.1:8787/drive", InternxtConfig.resolveApiBaseUrl("http://127.0.0.1:8787/drive"))
        assertEquals("http://localhost:9/drive", InternxtConfig.resolveApiBaseUrl(" http://localhost:9/drive "))
        assertEquals("http://[::1]:8787/drive", InternxtConfig.resolveApiBaseUrl("http://[::1]:8787/drive"))
        assertEquals(InternxtConfig.API_BASE_URL, InternxtConfig.resolveApiBaseUrl(null))
        assertEquals(InternxtConfig.API_BASE_URL, InternxtConfig.resolveApiBaseUrl("   "))
        assertNull(InternxtConfig.seamLoopbackHost(null))
        assertEquals(
            InternxtConfig.API_BASE_URL,
            InternxtConfig(credentialProtector = null).apiBaseUrl,
            "with the env var unset the config carries the constant",
        )
    }

    // --- 2. validation: what is refused ---

    @Test
    fun `seam refuses https non-loopback and garbage with a message naming the variable`() {
        for (bad in listOf("https://127.0.0.1:8787/drive", "http://gateway.internxt.com/drive", "not a url", "127.0.0.1:8787")) {
            val ex = assertFailsWith<IllegalStateException>("\"$bad\" must be refused") {
                InternxtConfig.resolveApiBaseUrl(bad)
            }
            assertTrue(ex.message!!.contains("INTERNXT_API_URL"), "the message must name the variable: ${ex.message}")
            assertTrue(ex.message!!.contains("http://127.0.0.1"), "the message must name the accepted form: ${ex.message}")
        }
    }

    @Test
    fun `seam loopback host is derived with brackets stripped`() {
        assertEquals("127.0.0.1", InternxtConfig.seamLoopbackHost("http://127.0.0.1:8787/drive"))
        assertEquals("localhost", InternxtConfig.seamLoopbackHost("http://localhost:9"))
        assertEquals("::1", InternxtConfig.seamLoopbackHost("http://[::1]:8787/drive"))
    }

    // --- 3. the auth calls use the overridden base ---

    @Test
    fun `auth service sends the seam base url on the refresh call`() =
        runTest {
            val dir = TestScratch.directory("internxt-seam-auth-")
            try {
                val creds =
                    InternxtCredentials(
                        jwt = "stale-jwt",
                        mnemonic = "test-mnemonic",
                        rootFolderId = "test-root",
                        email = "test@example.invalid",
                    )
                Files.createDirectories(dir)
                Files.writeString(dir.resolve("credentials.json"), Json.encodeToString(InternxtCredentials.serializer(), creds))
                val seen = mutableListOf<HttpRequestData>()
                val engine =
                    MockEngine { request ->
                        seen += request
                        respond(
                            content = """{"newToken":"fresh-jwt"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                val auth =
                    AuthService(
                        InternxtConfig(credentialProtector = null, tokenPath = dir, apiBaseUrl = "http://127.0.0.1:8787/drive"),
                        httpClient = HttpClient(engine),
                    ).also { it.initialize() }
                try {
                    assertEquals("fresh-jwt", auth.getValidCredentials(forceRefresh = true).jwt)
                } finally {
                    auth.close()
                }
                assertEquals(1, seen.size)
                assertEquals(
                    "http://127.0.0.1:8787/drive/users/refresh",
                    seen.single().url.toString(),
                    "the refresh call must go to the seam's base",
                )
            } finally {
                Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }

    // --- 4. the listings use the overridden base ---

    @Test
    fun `api service sends the seam base url on the account listings`() =
        runTest {
            val seen = mutableListOf<HttpRequestData>()
            val engine =
                MockEngine { request ->
                    seen += request
                    respond(content = "[]", status = HttpStatusCode.OK, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            val service =
                InternxtApiService(
                    InternxtConfig(credentialProtector = null, apiBaseUrl = "http://127.0.0.1:8787/drive"),
                    credentialsProvider = { _, _ ->
                        InternxtCredentials(
                            jwt = "test-jwt",
                            mnemonic = "test-mnemonic",
                            rootFolderId = "test-root",
                            email = "test@example.invalid",
                        )
                    },
                    driveBudget = HttpRetryBudget(maxConcurrency = 2, minSpacingMs = 0, stormSpacingMs = 0),
                    httpClient = HttpClient(engine),
                )
            assertEquals(emptyList<InternxtFolder>(), service.listFolders())
            assertEquals(emptyList<InternxtFile>(), service.listFiles())
            service.close()
            assertEquals(
                listOf("http://127.0.0.1:8787/drive/folders", "http://127.0.0.1:8787/drive/files"),
                seen.map { it.url.toString().substringBefore('?') },
                "the account listings must go to the seam's base",
            )
        }

    // --- 5. the metrics classifier still knows the seam's requests ---

    @Test
    fun `classifier keeps classifying seam requests as api by path`() {
        val host = InternxtConfig.seamLoopbackHost("http://127.0.0.1:8787/drive")!!
        val classifier = InternxtEndpoints.classifierFor(seamHost = host)
        assertEquals("GET /drive/folders/content/{id}", classifier.classify("GET", host, "/drive/folders/content/abc"))
        assertEquals(
            "GET /drive/folders/v2/content/{id}/files",
            classifier.classify("GET", host, "/drive/folders/v2/content/abc/files"),
        )
        assertEquals("POST /drive/auth/login", classifier.classify("POST", host, "/drive/auth/login"))
        // A pre-signed shard URL on another host stays external.
        assertEquals("GET external", classifier.classify("GET", "shard-1.example.com", "/shards/aabbcc"))
    }

    @Test
    fun `classifier without the seam keeps loopback requests external`() {
        val classifier: EndpointClassifier = InternxtEndpoints.classifierFor(seamHost = null)
        assertEquals("GET external", classifier.classify("GET", "127.0.0.1", "/drive/folders/content/abc"))
        assertEquals(
            "GET /drive/folders/content/{id}",
            classifier.classify("GET", "gateway.internxt.com", "/drive/folders/content/abc"),
        )
    }
}
