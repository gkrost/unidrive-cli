package org.krost.unidrive.internxt

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.PermanentUploadFailureException
import org.krost.unidrive.testing.TestScratch

/**
 * #1352: the download side refuses a shard URL that is not https before any request (archive#83 A.2); the upload side had
 * no such rule — the shard PUT sent the ciphertext to whatever URL the bridge handed out. The presigned URL is a bearer
 * capability: over plain http it travels in clear and the ciphertext can be replaced on the way, while the client reports
 * a successful upload. The refusal fires before the request exists, so no ciphertext byte leaves.
 */
class InternxtShardPutHttpsTest {
    private val bucket = "6928426c1a2316b856c9ab81"
    private var shardUrl = "http://shard-host.invalid/plain-put"
    private val requestLog = mutableListOf<String>()
    private val tmp: Path = TestScratch.directory("ud-shardput-https-")

    @AfterTest
    fun cleanUp() {
        tmp.toFile().deleteRecursively()
    }

    private fun newProvider(): InternxtProvider {
        val payloadB64 =
            java.util.Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString("""{"exp":9999999999}""".toByteArray())
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        return InternxtProvider(
            InternxtConfig(credentialProtector = null, tokenPath = tmp),
            httpClient = HttpClient(
                MockEngine { request ->
                    val url = request.url.toString()
                    requestLog += "${request.method.value} $url"
                    when {
                        url.contains("/v2/buckets/") && url.contains("/files/start") ->
                            respond("""{"uploads":[{"index":0,"uuid":"shard-1","url":"$shardUrl"}]}""", HttpStatusCode.OK, json)
                        // A request that reaches here is a byte that left the client; only an https URL may.
                        url.contains("shard-host.invalid") -> {
                            readBodyToEnd(request.body)
                            respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "\"etag-shard\""))
                        }
                        url.contains("/v2/buckets/") && url.contains("/files/finish") ->
                            respond("""{"id":"bucket-entry-1","index":"${"aa".repeat(32)}","bucket":"$bucket","name":"enc"}""", HttpStatusCode.OK, json)
                        request.url.encodedPath == "/drive/files" && request.method == HttpMethod.Post ->
                            respond("""{"uuid":"new-uuid","plainName":"x","type":"txt","size":"1","bucket":"$bucket","status":"EXISTS"}""", HttpStatusCode.OK, json)
                        else -> respond("""{"error":"unexpected ${request.method.value} $url"}""", HttpStatusCode.NotFound, json)
                    }
                },
            ),
            credentials =
                org.krost.unidrive.internxt.model.InternxtCredentials(
                    jwt = "header.$payloadB64.signature",
                    mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
                    rootFolderId = "root-folder-uuid",
                    email = "test@example.invalid",
                    bridgeUser = "bridge-user",
                    bridgeUserId = "bridge-secret",
                    bucket = bucket,
                ),
        )
    }

    @Test
    fun `a shard PUT over plain http is refused before any byte is sent`() =
        runTest {
            val provider = newProvider()
            try {
                val local = tmp.resolve("letter.txt").also { Files.write(it, ByteArray(5000) { i -> (i % 251).toByte() }) }

                val e = assertFailsWith<PermanentUploadFailureException> { provider.upload(local, "/letter.txt", existingRemoteId = null, onProgress = null) }

                assertTrue("not https" in e.message.orEmpty(), "the refusal names the scheme: ${e.message}")
                assertTrue(
                    requestLog.none { it.contains("shard-host.invalid") },
                    "no request reached the shard host: $requestLog",
                )
            } finally {
                provider.close()
            }
        }

    // The presigned URL can carry a signed token: the refusal names the scheme, never the URL.
    @Test
    fun `a shard PUT refusal never names the URL`() =
        runTest {
            shardUrl = "http://shard-host.invalid/plain-put?X-Amz-Signature=secret-token"
            val provider = newProvider()
            try {
                val local = tmp.resolve("token.txt").also { Files.write(it, ByteArray(100)) }

                val e = assertFailsWith<PermanentUploadFailureException> { provider.upload(local, "/token.txt", existingRemoteId = null, onProgress = null) }

                assertFalse("shard-host" in e.message.orEmpty(), "the host is not in the message: ${e.message}")
                assertFalse("secret-token" in e.message.orEmpty(), "the token is not in the message: ${e.message}")
            } finally {
                provider.close()
            }
        }

    // Fail closed: only a URL that parses and names https is sent to; any other spelling, no scheme, or no parse is refused.
    @Test
    fun `a shard URL that is not https, has no scheme or does not parse is refused before any byte is sent`() =
        runTest {
            val refused =
                listOf(
                    "HTTP://shard-host.invalid/upper-http",
                    "ftp://shard-host.invalid/ftp",
                    "//shard-host.invalid/no-scheme",
                    "shard-host.invalid/bare",
                    "https://shard-host.invalid/does not parse",
                )
            for (candidate in refused) {
                shardUrl = candidate
                requestLog.clear()
                val provider = newProvider()
                try {
                    val local = tmp.resolve("refused.txt").also { Files.write(it, ByteArray(100)) }

                    assertFailsWith<PermanentUploadFailureException>(candidate) { provider.upload(local, "/refused.txt", existingRemoteId = null, onProgress = null) }

                    assertTrue(requestLog.none { it.contains("shard-host.invalid") }, "$candidate: no request reached the shard host: $requestLog")
                } finally {
                    provider.close()
                }
            }
        }

    // The scheme is compared without regard to case (RFC 3986 3.1): an upper-case HTTPS URL is not refused.
    @Test
    fun `a shard URL with an upper-case HTTPS scheme is sent to`() =
        runTest {
            shardUrl = "HTTPS://shard-host.invalid/upper-https"
            val provider = newProvider()
            try {
                val local = tmp.resolve("upper.txt").also { Files.write(it, ByteArray(100)) }

                provider.upload(local, "/upper.txt", existingRemoteId = null, onProgress = null)

                assertTrue(requestLog.any { it.startsWith("PUT ") && it.contains("shard-host.invalid") }, "the PUT reached the shard host: $requestLog")
            } finally {
                provider.close()
            }
        }
}
