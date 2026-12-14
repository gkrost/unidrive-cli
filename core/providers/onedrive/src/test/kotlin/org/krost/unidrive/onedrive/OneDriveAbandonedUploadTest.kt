package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/universal-drive-core#1385: the mount deletes a new file while its upload runs. The client cancels the upload (the worker's
 * coroutine is cancelled, which keeps the session for a resume) and then unlinks the never-uploaded row. On OneDrive Personal the
 * `fail` session had created an empty item at the name (#69), so without this the cloud keeps an empty file no row names and its
 * folder refuses rmdir. [OneDriveProvider.abandonNewUpload] cancels the session and removes that item, and only that item.
 *
 * Invariants, one test each:
 * 1. the stored session of the given-up upload is cancelled on the server and forgotten;
 * 2. the empty item the session reserved, still there after the cancel, is deleted by id under its eTag;
 * 3. an empty item of another id at the name (someone's file) is never deleted;
 * 4. the reserved item once it holds bytes (the upload's own final chunk landed, or another client wrote into it) is never deleted;
 * 5. the reserved item that changed between the lookup and the delete (412) stays, and the abandon does not fail;
 * 6. a transient failure of the lookup is thrown (the engine keeps the row and asks again), a terminal one is not;
 * 7. a path with no session and no reservation costs no request.
 */
class OneDriveAbandonedUploadTest {
    private val size = 5 * 1024 * 1024
    private val stubETag = "\"stub-etag,1\""
    private lateinit var tokenDir: Path

    @BeforeTest
    fun setUp() {
        tokenDir = TestScratch.directory("ud-abandon")
    }

    @AfterTest
    fun tearDown() {
        Files.walk(tokenDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }

    private fun json() = headersOf(HttpHeaders.ContentType, "application/json")

    // The drive: [itemAtName] is what sits at /big.bin (id to size; null: nothing). A `fail` session create on a free name
    // reserves the empty `stub-id`. A chunk PUT is cancelled (the worker was cancelled mid-upload). [cancelRemovesStub]: the
    // DELETE of the session removes the empty item, as measured on Personal (#69); else the cancel answers 500.
    private inner class Drive {
        var itemAtName: Pair<String, Long>? = null
        var cancelRemovesStub = true
        var lookupStatus: HttpStatusCode? = null
        var itemDeleteStatus: HttpStatusCode? = null
        val requests = mutableListOf<String>()
        val itemDeleteIfMatch = mutableListOf<String?>()

        fun engine() =
            MockEngine { request ->
                val url = request.url.toString()
                val path = request.url.encodedPath
                requests += "${request.method.value} ${if (url.startsWith("https://upload.example/")) "upload-url" else path.substringAfter("/drive/")}"
                when {
                    request.method == HttpMethod.Post && path.endsWith("/createUploadSession") -> {
                        if (itemAtName == null) itemAtName = "stub-id" to 0L
                        respond("""{"uploadUrl":"https://upload.example/s","expirationDateTime":"2030-01-01T00:00:00Z"}""", HttpStatusCode.OK, json())
                    }
                    request.method == HttpMethod.Put && url.startsWith("https://upload.example/") ->
                        throw CancellationException("the upload worker was cancelled")
                    request.method == HttpMethod.Delete && url.startsWith("https://upload.example/") ->
                        if (cancelRemovesStub) {
                            if (itemAtName?.let { it.first == "stub-id" && it.second == 0L } == true) itemAtName = null
                            respond("", HttpStatusCode.NoContent)
                        } else {
                            respond("{}", HttpStatusCode.InternalServerError, json())
                        }
                    request.method == HttpMethod.Get && path.endsWith("root:/big.bin") -> {
                        lookupStatus?.let { return@MockEngine respond("""{"error":{"code":"x","message":"x"}}""", it, json()) }
                        val (id, itemSize) = itemAtName ?: return@MockEngine respond(
                            """{"error":{"code":"itemNotFound","message":"none"}}""",
                            HttpStatusCode.NotFound,
                            json(),
                        )
                        respond(
                            """{"id":"$id","name":"big.bin","size":$itemSize,"eTag":${JsonPrimitive(stubETag)},
                               "file":{"mimeType":"application/octet-stream"},"parentReference":{"path":"/drive/root:"}}""",
                            HttpStatusCode.OK,
                            json(),
                        )
                    }
                    request.method == HttpMethod.Delete && path.contains("/items/") -> {
                        itemDeleteIfMatch += request.headers[HttpHeaders.IfMatch]
                        itemDeleteStatus?.let { return@MockEngine respond("""{"error":{"code":"x","message":"x"}}""", it, json()) }
                        if (itemAtName?.first == path.substringAfterLast('/')) itemAtName = null
                        respond("", HttpStatusCode.NoContent)
                    }
                    else -> respond("{}", HttpStatusCode.OK, json())
                }
            }
    }

    private fun providerFor(drive: Drive) =
        OneDriveProvider(
            graphApi = GraphApiService(config = OneDriveConfig(tokenPath = tokenDir), httpClient = HttpClient(drive.engine()), tokenProvider = { _, _ -> "test-token" }),
        )

    // The mount's upload of a new file is cancelled after its session reserved the stub: the session stays stored for a resume.
    private suspend fun cancelledUpload(drive: Drive) {
        val local = TestScratch.file("ud-abandon", ".bin").also { Files.write(it, ByteArray(size) { 7 }) }
        val provider = providerFor(drive)
        try {
            assertFailsWith<CancellationException> { provider.upload(local, "/big.bin", existingRemoteId = null) }
        } finally {
            provider.close()
            Files.deleteIfExists(local)
        }
        assertNotNull(UploadSessionStore(tokenDir).getSession("/big.bin"), "a cancelled upload keeps its session for a resume")
        assertTrue(UploadReservationStore(tokenDir).holds("/big.bin", "stub-id"), "the session's empty item is recorded")
        drive.requests.clear()
    }

    private suspend fun abandon(drive: Drive) {
        val provider = providerFor(drive)
        try {
            provider.abandonNewUpload("/big.bin")
        } finally {
            provider.close()
        }
    }

    @Test
    fun `abandoning a cancelled new upload cancels its session on the server and forgets it`() =
        runTest {
            val drive = Drive()
            cancelledUpload(drive)

            abandon(drive)

            assertTrue("DELETE upload-url" in drive.requests, "the session is cancelled on the server: ${drive.requests}")
            assertNull(UploadSessionStore(tokenDir).getSession("/big.bin"), "the session is forgotten: no later upload resumes it")
            assertNull(drive.itemAtName, "the cancel removed the session's empty item")
        }

    @Test
    fun `abandoning a new upload whose cancel left the placeholder deletes the reserved empty item under its eTag`() =
        runTest {
            val drive = Drive()
            cancelledUpload(drive)
            drive.cancelRemovesStub = false

            abandon(drive)

            assertNull(drive.itemAtName, "the session's empty item is gone: ${drive.requests}")
            assertEquals(listOf<String?>(stubETag), drive.itemDeleteIfMatch, "the delete is guarded by the eTag of the empty item it saw")
            assertFalse(UploadReservationStore(tokenDir).holds("/big.bin", "stub-id"), "the reservation goes with its item")
        }

    @Test
    fun `abandoning a new upload never deletes an empty item of another id at the name`() =
        runTest {
            val drive = Drive()
            cancelledUpload(drive)
            drive.cancelRemovesStub = false
            // The stub went another way and someone created an empty file of the same name.
            drive.itemAtName = "other-id" to 0L

            abandon(drive)

            assertEquals("other-id" to 0L, drive.itemAtName, "someone's empty file stays")
            assertTrue(drive.itemDeleteIfMatch.isEmpty(), "no item delete was sent: ${drive.requests}")
        }

    @Test
    fun `abandoning a new upload never deletes its reserved item once it holds bytes`() =
        runTest {
            val drive = Drive()
            cancelledUpload(drive)
            drive.cancelRemovesStub = false
            // The upload's final chunk landed after all, or another client wrote into the item: it is a file now.
            drive.itemAtName = "stub-id" to 1234L

            abandon(drive)

            assertEquals("stub-id" to 1234L, drive.itemAtName)
            assertTrue(drive.itemDeleteIfMatch.isEmpty(), "no item delete was sent: ${drive.requests}")
        }

    @Test
    fun `abandoning a new upload keeps the reserved item when it changed after the lookup`() =
        runTest {
            val drive = Drive()
            cancelledUpload(drive)
            drive.cancelRemovesStub = false
            drive.itemDeleteStatus = HttpStatusCode.PreconditionFailed

            abandon(drive) // does not throw: the item is someone's write now, and it stays

            assertEquals(listOf<String?>(stubETag), drive.itemDeleteIfMatch)
            assertEquals("stub-id" to 0L, drive.itemAtName)
        }

    @Test
    fun `a transient failure of the placeholder lookup fails the abandon so the row is kept`() =
        runTest {
            val drive = Drive()
            cancelledUpload(drive)
            drive.cancelRemovesStub = false
            drive.lookupStatus = HttpStatusCode.InternalServerError

            assertFailsWith<GraphApiException> { abandon(drive) }
            assertTrue(drive.itemDeleteIfMatch.isEmpty())
            assertTrue(UploadReservationStore(tokenDir).holds("/big.bin", "stub-id"), "the reservation stays for the retry")
        }

    @Test
    fun `a terminal refusal of the placeholder delete is logged and does not fail the abandon`() =
        runTest {
            val drive = Drive()
            cancelledUpload(drive)
            drive.cancelRemovesStub = false
            drive.itemDeleteStatus = HttpStatusCode.Forbidden

            abandon(drive) // a refusal that a retry cannot change must not make the file undeletable

            assertEquals("stub-id" to 0L, drive.itemAtName)
        }

    @Test
    fun `abandoning a path with no session and no reservation sends nothing`() =
        runTest {
            val drive = Drive().apply { itemAtName = "other-id" to 0L }

            abandon(drive)

            assertTrue(drive.requests.isEmpty(), "no request: ${drive.requests}")
            assertEquals("other-id" to 0L, drive.itemAtName)
        }
}
