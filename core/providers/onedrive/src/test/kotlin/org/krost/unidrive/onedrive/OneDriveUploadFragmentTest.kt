package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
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
    fun `a config constructed directly refuses a fragment size Graph would refuse`() {
        for (bad in listOf(0, 7, 55)) {
            assertFailsWith<IllegalArgumentException>("$bad MiB must be refused") { OneDriveConfig(tokenPath = tokenDir, uploadFragmentMib = bad) }
        }
        assertEquals(25, OneDriveConfig(tokenPath = tokenDir, uploadFragmentMib = 25).uploadFragmentMib)
    }

    @Test
    fun `a config copied with a fragment size Graph would refuse is refused`() {
        val valid = OneDriveConfig(tokenPath = tokenDir)
        for (bad in listOf(0, 7, 55)) {
            assertFailsWith<IllegalArgumentException>("$bad MiB must be refused") { valid.copy(uploadFragmentMib = bad) }
        }
        assertEquals(30, valid.copy(uploadFragmentMib = 30).uploadFragmentMib)
    }

    @Test
    fun `a session resumed at 10 MiB with 30 MiB fragments sends 10 to 40 then only the last 5 MiB after a lost answer`() =
        runTest {
            val mib = 1024L * 1024L
            val fileSize = 45 * mib
            val local = TestScratch.file(tokenDir, "resume-fragments", ".bin")
            val content = ByteArray(fileSize.toInt()) { (it % 251).toByte() } // position-dependent: a fragment read from the wrong offset differs
            Files.write(local, content)
            val uploadUrl = "https://upload.example/resume-fragments"
            // A session an earlier attempt opened (with 10 MiB fragments): the server holds its first 10 MiB.
            UploadSessionStore(tokenDir).put("/big.bin", uploadUrl, java.time.Instant.now().plusSeconds(3600), fileSize, Files.getLastModifiedTime(local).toMillis(), conflictBehavior = "replace")
            val ranges = mutableListOf<String?>()
            val bodies = mutableListOf<ByteArray>()
            val probeAnswers = ArrayDeque(listOf(10 * mib, 40 * mib))
            var sessionsCreated = 0
            var lost = false
            val engine =
                MockEngine { request ->
                    when {
                        request.method == HttpMethod.Post && request.url.encodedPath.endsWith("/createUploadSession") -> {
                            sessionsCreated++
                            respond("{}", HttpStatusCode.InternalServerError, jsonHeaders())
                        }
                        request.method == HttpMethod.Get && request.url.toString() == uploadUrl ->
                            respond("""{"nextExpectedRanges":["${probeAnswers.removeFirst()}-"],"expirationDateTime":"2030-01-01T00:00:00Z"}""", HttpStatusCode.OK, jsonHeaders())
                        request.method == HttpMethod.Put && request.url.toString() == uploadUrl -> {
                            ranges += request.headers["Content-Range"]
                            bodies += request.body.toByteArray() // the server takes the whole fragment
                            when {
                                !lost -> {
                                    lost = true
                                    throw IOException("the server prematurely closed the connection") // committed, the answer lost
                                }
                                else -> respond("""{"id":"big-id","name":"big.bin","size":$fileSize,"file":{"mimeType":"application/octet-stream"}}""", HttpStatusCode.Created, jsonHeaders())
                            }
                        }
                        else -> respond("{}", HttpStatusCode.OK, jsonHeaders())
                    }
                }
            val source = CountingUploadSource(org.krost.unidrive.PathUploadSource(local))
            val service = GraphApiService(config = OneDriveConfig(tokenPath = tokenDir, uploadFragmentMib = 30), httpClient = HttpClient(engine), tokenProvider = { _, _ -> "test-token" })
            try {
                assertEquals("big-id", service.uploadLargeFileFrom(source, "/big.bin", conflictBehavior = "replace").id)
            } finally {
                service.close()
            }

            assertEquals(0, sessionsCreated, "the stored session is resumed, not replaced")
            assertEquals(
                listOf<String?>("bytes ${10 * mib}-${40 * mib - 1}/$fileSize", "bytes ${40 * mib}-${45 * mib - 1}/$fileSize"),
                ranges,
                "one 30 MiB fragment from the resumed offset, then after the lost answer and the probe at 40 MiB only the final 5 MiB",
            )
            assertEquals(35 * mib, source.bytesRead.get(), "no byte the server holds is read again: 30 MiB, then 5 MiB")
            assertEquals(listOf(10 * mib, 40 * mib), source.opens, "the source is opened at the resumed offset, then at the probed one")
            assertEquals(listOf(30 * mib, 5 * mib), bodies.map { it.size.toLong() }, "each fragment carries exactly its range")
            assertTrue(content.copyOfRange((10 * mib).toInt(), (40 * mib).toInt()).contentEquals(bodies[0]), "the first fragment is bytes [10, 40) MiB of the file")
            assertTrue(content.copyOfRange((40 * mib).toInt(), (45 * mib).toInt()).contentEquals(bodies[1]), "the last fragment is bytes [40, 45) MiB of the file")
            assertEquals(0, probeAnswers.size, "the session was probed on resume and once after the lost answer")
        }

    /** [delegate] with a count of the bytes read through every stream it opens. */
    private class CountingUploadSource(private val delegate: org.krost.unidrive.UploadSource) : org.krost.unidrive.UploadSource by delegate {
        val bytesRead = java.util.concurrent.atomic.AtomicLong()
        val opens = mutableListOf<Long>()

        override fun open(offset: Long): java.io.InputStream =
            object : java.io.FilterInputStream(delegate.open(offset).also { opens += offset }) {
                override fun read(): Int = super.read().also { if (it >= 0) bytesRead.incrementAndGet() }

                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytesRead.addAndGet(it.toLong()) }
            }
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
