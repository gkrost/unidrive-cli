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
    private val shardUrl = "http://shard-host.invalid/plain-put"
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
                        // A request that reaches here is a byte that left the client; the test must never see it.
                        url == shardUrl -> respond("", HttpStatusCode.OK)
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
}
