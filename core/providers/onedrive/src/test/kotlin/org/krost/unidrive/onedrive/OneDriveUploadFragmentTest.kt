package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.krost.unidrive.testing.TestScratch

/** The profile key `upload_fragment_mb`: the size of one upload-session fragment, 10 MiB unless the profile says otherwise. */
class OneDriveUploadFragmentTest {
    private lateinit var tokenDir: Path

    @BeforeTest
    fun setUp() {
        tokenDir = TestScratch.directory("ud-upload-fragment")
    }

    @AfterTest
    fun tearDown() {
        Files.walk(tokenDir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }

    @Test
    fun `an absent or blank key keeps the 10 MiB default`() {
        assertEquals(10, OneDriveConfig.resolveUploadFragmentMib(null))
        assertEquals(10, OneDriveConfig.resolveUploadFragmentMib(""))
        assertEquals(10, OneDriveConfig.resolveUploadFragmentMib("  "))
        assertEquals(10, OneDriveConfig().uploadFragmentMib)
    }

    @Test
    fun `a multiple of 5 MiB up to 50 is taken as it is`() {
        for (mib in listOf(5, 10, 15, 25, 30, 50)) {
            assertEquals(mib, OneDriveConfig.resolveUploadFragmentMib(mib.toString()))
        }
        assertEquals(25, OneDriveConfig.resolveUploadFragmentMib(" 25 "))
    }

    @Test
    fun `a value Graph would refuse is refused before any upload`() {
        // 32 MiB is not a multiple of 320 KiB: 32 * 1024 / 320 = 102.4
        for (bad in listOf("32", "0", "-5", "4", "55", "60", "100", "ten", "10.5")) {
            assertFailsWith<IllegalArgumentException>("'$bad' must be refused") { OneDriveConfig.resolveUploadFragmentMib(bad) }
        }
    }

    @Test
    fun `every accepted fragment is a whole multiple of 320 KiB`() {
        for (mib in 5..50 step 5) assertEquals(0L, mib * 1024L * 1024L % (320L * 1024L), "$mib MiB")
    }

    @Test
    fun `the factory takes a valid profile key and refuses a bad one`() {
        val factory = OneDriveProviderFactory()
        factory.create(mapOf("upload_fragment_mb" to "20"), tokenDir).close()
        factory.create(emptyMap(), tokenDir).close()
        assertFailsWith<IllegalArgumentException> { factory.create(mapOf("upload_fragment_mb" to "7"), tokenDir) }
    }

    @Test
    fun `a 21 MiB file goes out in 3 fragments by default and in 5 with upload_fragment_mb 5`() =
        runTest {
            assertEquals(listOf("bytes 0-10485759/22020096", "bytes 10485760-20971519/22020096", "bytes 20971520-22020095/22020096"), rangesOf(OneDriveConfig(tokenPath = tokenDir)))
            assertEquals(
                listOf(
                    "bytes 0-5242879/22020096",
                    "bytes 5242880-10485759/22020096",
                    "bytes 10485760-15728639/22020096",
                    "bytes 15728640-20971519/22020096",
                    "bytes 20971520-22020095/22020096",
                ),
                rangesOf(OneDriveConfig(tokenPath = tokenDir, uploadFragmentMib = 5)),
            )
        }

    private suspend fun rangesOf(config: OneDriveConfig): List<String?> {
        val fileSize = 21 * 1024 * 1024
        val local = TestScratch.file(tokenDir, "fragments", ".bin")
        Files.write(local, ByteArray(fileSize) { 3 })
        val uploadUrl = "https://upload.example/fragments"
        val ranges = mutableListOf<String?>()
        val engine =
            MockEngine { request ->
                when {
                    request.method == HttpMethod.Post && request.url.encodedPath.endsWith("/createUploadSession") ->
                        respond("""{"uploadUrl":"$uploadUrl","expirationDateTime":"2030-01-01T00:00:00Z"}""", HttpStatusCode.OK, jsonHeaders())
                    request.method == HttpMethod.Put && request.url.toString() == uploadUrl -> {
                        ranges += request.headers["Content-Range"]
                        val last = request.headers["Content-Range"]!!.let { it.substringAfter('-').substringBefore('/').toLong() == fileSize - 1L }
                        if (last) {
                            respond(
                                """{"id":"frag-id","name":"fragments.bin","size":$fileSize,"file":{"mimeType":"application/octet-stream"}}""",
                                HttpStatusCode.Created,
                                jsonHeaders(),
                            )
                        } else {
                            respond("""{"nextExpectedRanges":[]}""", HttpStatusCode.Accepted, jsonHeaders())
                        }
                    }
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
                }
            }
        val service = GraphApiService(config = config, httpClient = HttpClient(engine), tokenProvider = { _, _ -> "test-token" })
        try {
            service.uploadLargeFile(local, "/fragments.bin")
        } finally {
            service.close()
            Files.deleteIfExists(local)
        }
        return ranges
    }

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")
}
