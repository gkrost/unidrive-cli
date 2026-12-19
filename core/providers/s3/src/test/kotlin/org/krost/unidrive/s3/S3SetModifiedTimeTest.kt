package org.krost.unidrive.s3

import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.Capability
import org.krost.unidrive.CapabilityResult
import org.krost.unidrive.RemoteConflictException
import org.krost.unidrive.testing.TestScratch
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #968: a time set after the upload reaches the bucket. S3 changes no metadata in place, so the object is copied onto itself
 * with the new `x-amz-meta-mtime` (owner decision 2026-12-10): one server-side request, no bytes sent again, the object's
 * other metadata and content headers kept. The item answered is the one the next listing delivers (its time is the copy's
 * Last-Modified: a listing carries no user metadata, #875).
 */
class S3SetModifiedTimeTest {
    private val dir = TestScratch.directory("s3-set-mtime")
    private val time = Instant.parse("2020-05-06T07:08:09.123Z")

    private fun provider(fake: FakeS3) = S3Provider(S3Config("b", "us-east-1", "http://localhost:9000", "AK", "SK", dir), fake.engine)

    private fun copies(fake: FakeS3) = fake.count { it.method == HttpMethod.Put && it.headers["x-amz-copy-source"] != null }

    @Test
    fun `the provider declares the capability`() {
        assertTrue(Capability.SetModifiedTime in provider(FakeS3()).capabilities())
    }

    @Test
    fun `the listing's time is not the time it sets, so the caller asks the provider`() {
        // A listing carries Last-Modified, not x-amz-meta-mtime (#875): a row holding the time asked proves nothing.
        assertEquals(false, provider(FakeS3()).listsSettableTime)
    }

    @Test
    fun `an object whose Last-Modified is the time asked but whose mtime is another is copied once`() =
        runTest {
            val fake = FakeS3()
            fake.put("a.txt", "the bytes", meta = mapOf("mtime" to "1.000000000"))
            val listed = fake.objects.getValue("a.txt").lastModified
            val s3 = provider(fake)

            val first = assertIs<CapabilityResult.Success<org.krost.unidrive.CloudItem>>(s3.setModifiedTime("a.txt", "/a.txt", listed, ifMatch = fake.objects.getValue("a.txt").etag)).value
            assertEquals(S3Api.epochText(listed), fake.objects.getValue("a.txt").meta["mtime"])
            s3.setModifiedTime("a.txt", "/a.txt", listed, ifMatch = first.version)

            assertEquals(1, copies(fake), "the second request finds the time set and copies nothing")
        }

    @Test
    fun `a time 1 ms before 1970 set twice is written as the instant it is and copied once`() =
        runTest {
            // #1604: the mtime was written -1.999000000 for -1 ms and read back as -1999 ms, so a repeat copied again.
            val fake = FakeS3()
            fake.put("a.txt", "the bytes", meta = mapOf("mtime" to "1.000000000"))
            val s3 = provider(fake)
            val beforeEpoch = Instant.ofEpochMilli(-1)

            val first = assertIs<CapabilityResult.Success<org.krost.unidrive.CloudItem>>(s3.setModifiedTime("a.txt", "/a.txt", beforeEpoch, ifMatch = fake.objects.getValue("a.txt").etag)).value
            assertEquals("-0.001000000", fake.objects.getValue("a.txt").meta["mtime"])
            s3.setModifiedTime("a.txt", "/a.txt", beforeEpoch, ifMatch = first.version)

            assertEquals(1, copies(fake), "the second request reads back the time it set and copies nothing")
        }

    @Test
    fun `the object is copied onto itself with the new mtime and keeps its bytes, metadata and content type`() =
        runTest {
            val fake = FakeS3()
            fake.put("a.txt", "the bytes", meta = mapOf("mtime" to "1.000000000", "sha256" to "abc", "owner" to "x"))
            fake.objects["a.txt"] = fake.objects.getValue("a.txt").withContentType("text/plain")
            val before = fake.objects.getValue("a.txt")

            val answer = provider(fake).setModifiedTime("a.txt", "/a.txt", time, ifMatch = before.etag)

            val item = assertIs<CapabilityResult.Success<org.krost.unidrive.CloudItem>>(answer).value
            val after = fake.objects.getValue("a.txt")
            assertEquals("the bytes", fake.text("a.txt"))
            assertEquals(mapOf("mtime" to S3Api.epochText(time), "sha256" to "abc", "owner" to "x"), after.meta)
            assertEquals("text/plain", after.contentType)
            assertEquals(1, copies(fake))
            val copy = fake.requests.single { it.headers["x-amz-copy-source"] != null }
            assertEquals("REPLACE", copy.headers["x-amz-metadata-directive"])
            assertEquals("\"${before.etag}\"", copy.headers["x-amz-copy-source-if-match"])
            assertEquals(0, fake.count { it.method == HttpMethod.Put && it.headers["x-amz-copy-source"] == null }, "no upload")
            // What the next listing delivers: the copy's Last-Modified (whole seconds) and its ETag.
            assertEquals(after.lastModified, item.modified)
            assertEquals(after.etag, item.version)
            assertEquals("/a.txt", item.path)
        }

    @Test
    fun `an object that changed since it was recorded is a conflict and is not copied`() =
        runTest {
            val fake = FakeS3()
            fake.put("a.txt", "another device's bytes")

            assertFailsWith<RemoteConflictException> { provider(fake).setModifiedTime("a.txt", "/a.txt", time, ifMatch = "the-recorded-etag") }

            assertEquals(0, copies(fake))
        }

    @Test
    fun `a copy refused for its precondition is a conflict`() =
        runTest {
            val fake = FakeS3()
            fake.put("a.txt", "the bytes")
            fake.failures += Triple({ r -> r.headers["x-amz-copy-source"] != null }, 412, "PreconditionFailed")

            assertFailsWith<RemoteConflictException> {
                provider(fake).setModifiedTime("a.txt", "/a.txt", time, ifMatch = fake.objects.getValue("a.txt").etag)
            }
        }

    @Test
    fun `an object that already carries the time is not copied again`() =
        runTest {
            val fake = FakeS3()
            fake.put("a.txt", "the bytes", meta = mapOf("mtime" to S3Api.epochText(time)))

            val answer = provider(fake).setModifiedTime("a.txt", "/a.txt", time, ifMatch = null)

            assertIs<CapabilityResult.Success<org.krost.unidrive.CloudItem>>(answer)
            assertEquals(0, copies(fake))
        }

    @Test
    fun `an object above the single-copy limit answers unsupported and is not touched`() =
        runTest {
            val fake = FakeS3()
            fake.putSized("big.bin", S3Config.MAX_SINGLE_COPY + 1)

            assertIs<CapabilityResult.Unsupported>(provider(fake).setModifiedTime("big.bin", "/big.bin", time, ifMatch = null))
            assertEquals(0, copies(fake))
        }

    @Test
    fun `an object encrypted with the bucket's own key stays encrypted after the copy`() =
        runTest {
            // A REPLACE copy takes the bucket's default encryption unless it names one; a bucket without a default would
            // store the copy unencrypted.
            val fake = FakeS3()
            fake.put("a.txt", "the bytes")
            fake.objects["a.txt"] = fake.objects.getValue("a.txt").let { FakeS3.Obj(it.bytes, it.size, it.etag, it.meta, it.lastModified, sse = "AES256") }

            assertIs<CapabilityResult.Success<org.krost.unidrive.CloudItem>>(provider(fake).setModifiedTime("a.txt", "/a.txt", time, ifMatch = null))

            assertEquals(1, copies(fake))
            assertEquals("AES256", fake.objects.getValue("a.txt").sse)
        }

    @Test
    fun `an object encrypted with a KMS key answers unsupported and is not touched`() =
        runTest {
            val fake = FakeS3()
            fake.put("a.txt", "the bytes")
            fake.objects["a.txt"] = fake.objects.getValue("a.txt").let { FakeS3.Obj(it.bytes, it.size, it.etag, it.meta, it.lastModified, sse = "aws:kms") }

            assertIs<CapabilityResult.Unsupported>(provider(fake).setModifiedTime("a.txt", "/a.txt", time, ifMatch = null))
            assertEquals(0, copies(fake))
        }

    private fun FakeS3.Obj.withContentType(type: String) = FakeS3.Obj(bytes, size, etag, meta, lastModified, sse, sseCustomer, contentType = type)
}
