package org.krost.unidrive.s3

import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.UploadSource
import org.krost.unidrive.testing.TestScratch
import java.time.Instant
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `x-amz-meta-mtime` is a signed decimal number of seconds, and the HEAD reads it back as one (gkrost/universal-drive-core#1604).
 * The formatter once joined the signed epoch second to the positive nanosecond adjustment, so every fractional instant
 * before 1970 was written as a different number (-1 ms as `-1.999000000`, read back as -1999 ms). It also formatted the
 * fraction in the process locale (ar-EG: Arabic-Indic digits). The expected values are literals, never the formatter's own output.
 */
class S3EpochTextTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("s3-epoch-text")
    }

    @AfterTest
    fun tearDown() {
        dir.toFile().deleteRecursively()
    }

    private val wire =
        listOf(
            -1L to "-0.001000000",
            -999L to "-0.999000000",
            -1000L to "-1.000000000",
            0L to "0.000000000",
            1234L to "1.234000000",
        )

    private val root = Locale.ROOT
    private val arabicEgypt = Locale.forLanguageTag("ar-EG")

    private inline fun inLocale(
        locale: Locale,
        block: () -> Unit,
    ) {
        val saved = Locale.getDefault()
        val savedFormat = Locale.getDefault(Locale.Category.FORMAT)
        try {
            Locale.setDefault(locale)
            block()
        } finally {
            Locale.setDefault(saved)
            Locale.setDefault(Locale.Category.FORMAT, savedFormat)
        }
    }

    // Every value is checked before the test fails, so one run shows the whole table.
    private fun writtenMismatches(locale: Locale): List<String> {
        val mismatches = mutableListOf<String>()
        inLocale(locale) {
            for ((ms, text) in wire) {
                val written = S3Api.epochText(Instant.ofEpochMilli(ms))
                if (written != text) mismatches += "$ms ms: expected $text, wrote $written"
            }
        }
        return mismatches
    }

    private suspend fun readBack(text: String): Instant? {
        val fake = FakeS3()
        fake.objects["t.txt"] = FakeS3.Obj(ByteArray(0), 0, "e", mapOf("mtime" to text), Instant.EPOCH)
        return api(fake).use { it.head("t.txt") }?.mtime
    }

    private suspend fun roundTripMismatches(locale: Locale): List<String> {
        val mismatches = mutableListOf<String>()
        inLocale(locale) {
            for ((ms, _) in wire) {
                val written = S3Api.epochText(Instant.ofEpochMilli(ms))
                val read = readBack(written)
                if (read != Instant.ofEpochMilli(ms)) mismatches += "$ms ms: wrote $written, read back ${read?.toEpochMilli()} ms"
            }
        }
        return mismatches
    }

    @Test
    fun `a fractional instant before 1970 is written as the signed decimal it is`() {
        assertEquals(emptyList(), writtenMismatches(root))
    }

    @Test
    fun `the mtime is written in ASCII digits under an Arabic locale`() {
        assertEquals(emptyList(), writtenMismatches(arabicEgypt))
    }

    @Test
    fun `a HEAD reads back exactly the instant the formatter wrote`() =
        runTest {
            assertEquals(emptyList(), roundTripMismatches(root))
        }

    @Test
    fun `a HEAD reads back exactly the instant the formatter wrote under an Arabic locale`() =
        runTest {
            assertEquals(emptyList(), roundTripMismatches(arabicEgypt))
        }

    @Test
    fun `the literal wire values read back as the instants they spell`() =
        runTest {
            for ((ms, text) in wire) assertEquals(Instant.ofEpochMilli(ms), readBack(text), text)
        }

    @Test
    fun `an upload of a source modified 1 ms before 1970 sends that instant`() =
        runTest {
            val fake = FakeS3()
            val bytes = "old".toByteArray()
            val source =
                object : UploadSource {
                    override val length = bytes.size.toLong()
                    override val modifiedMillis = -1L
                    override val createdMillis: Long? = null
                    override val resumeKey: String? = null
                    override val localPath: java.nio.file.Path? = null

                    override fun open(offset: Long) = bytes.inputStream().also { it.skip(offset) }

                    override fun ensureUnchanged() = Unit
                }

            S3Provider(S3Config("b", "us-east-1", "http://localhost:9000", "AK", "SK", dir), fake.engine)
                .upload(source, "/old.txt", existingRemoteId = null, ifMatchETag = null, onProgress = null)

            assertEquals("-0.001000000", fake.requests.single { it.method == HttpMethod.Put }.headers["x-amz-meta-mtime"])
        }

    private fun api(fake: FakeS3) = S3Api(S3Config("b", "us-east-1", "http://localhost:9000", "AK", "SK", dir), fake.engine)
}
