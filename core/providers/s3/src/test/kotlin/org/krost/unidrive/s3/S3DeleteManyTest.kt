package org.krost.unidrive.s3

import io.ktor.http.HttpMethod
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.Capability
import org.krost.unidrive.DeleteRequest
import org.krost.unidrive.ProviderException
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#972: S3's [S3Provider.deleteMany] is its DeleteObjects batch, with one answer per item.
 * If these are removed or loosened, a refused key can pass as deleted, or one bad key can fail its neighbours.
 */
class S3DeleteManyTest {
    private val dir = TestScratch.directory("s3-delete-many")

    private fun provider(fake: FakeS3) = S3Provider(S3Config("b", "us-east-1", "http://localhost:9000", "AK", "SK", dir), fake.engine)

    private fun file(key: String) = DeleteRequest(key, "/$key", isFolder = false)

    private fun FakeS3.batchCalls() = requests.count { it.method == HttpMethod.Post && it.query.containsKey("delete") }

    @Test
    fun `S3 declares the BatchDelete capability`() {
        assertTrue(Capability.BatchDelete in provider(FakeS3()).capabilities())
    }

    @Test
    fun `a batch of files is one DeleteObjects call and every item is answered null`() =
        runTest {
            val fake = FakeS3()
            listOf("a.txt", "b.txt", "c.txt", "keep.txt").forEach { fake.put(it, "x") }

            val answers = provider(fake).deleteMany(listOf(file("a.txt"), file("b.txt"), file("c.txt")))

            assertEquals(listOf(null, null, null), answers)
            assertEquals(1, fake.batchCalls())
            assertEquals(listOf("keep.txt"), fake.objects.keys.toList())
        }

    @Test
    fun `a partial failure names the refused item and the others are deleted`() =
        runTest {
            val fake = FakeS3()
            listOf("a.txt", "locked.txt", "c.txt").forEach { fake.put(it, "x") }
            fake.undeletable += "locked.txt"

            val answers = provider(fake).deleteMany(listOf(file("a.txt"), file("locked.txt"), file("c.txt")))

            assertNull(answers[0])
            assertTrue(answers[1] is ProviderException && "locked.txt" in answers[1]!!.message.orEmpty(), answers[1].toString())
            assertNull(answers[2])
            assertEquals(listOf("locked.txt"), fake.objects.keys.toList())
        }

    @Test
    fun `a folder id keeps its tree delete beside the batched files`() =
        runTest {
            val fake = FakeS3()
            fake.put("docs/", "")
            fake.put("docs/a.txt", "1")
            fake.put("f.txt", "2")

            val answers = provider(fake).deleteMany(listOf(DeleteRequest("docs/", "/docs", isFolder = true), file("f.txt")))

            assertEquals(listOf(null, null), answers)
            assertTrue(fake.objects.isEmpty())
        }

    @Test
    fun `a store without DeleteObjects is asked key by key and still answers per item`() =
        runTest {
            val fake = FakeS3()
            fake.put("a.txt", "1")
            fake.put("b.txt", "2")
            fake.failures += Triple({ r: FakeS3.Request -> r.method == HttpMethod.Post && r.query.containsKey("delete") }, 501, "NotImplemented")

            val answers = provider(fake).deleteMany(listOf(file("a.txt"), file("b.txt")))

            assertEquals(listOf(null, null), answers)
            assertTrue(fake.objects.isEmpty())
        }

    @Test
    fun `an empty batch sends nothing`() =
        runTest {
            val fake = FakeS3()
            assertEquals(emptyList(), provider(fake).deleteMany(emptyList()))
            assertEquals(0, fake.batchCalls())
        }

    @Test
    fun `a refused item keeps the S3 code the message and the request id`() =
        runTest {
            val fake = FakeS3()
            fake.put("locked.txt", "x")
            fake.undeletable += "locked.txt"

            val error = provider(fake).deleteMany(listOf(file("locked.txt")))[0]

            assertTrue(error is S3Exception, error.toString())
            assertEquals("AccessDenied", error.code)
            assertEquals(403, error.status)
            assertEquals(FakeS3.DELETE_REQUEST_ID, error.requestId)
            assertTrue(FakeS3.DELETE_REFUSAL_MESSAGE in error.message.orEmpty(), error.message)
        }

    @Test
    fun `a key with CR LF or CRLF is deleted as that exact key and no other`() =
        runTest {
            val fake = FakeS3()
            val keys = listOf("a\rb", "a\nb", "a\r\nb", "a b")
            keys.forEach { fake.put(it, "x") }

            val answers = provider(fake).deleteMany(keys.map(::file))

            assertEquals(List(keys.size) { null }, answers)
            assertEquals(1, fake.batchCalls())
            assertTrue(fake.objects.isEmpty(), fake.objects.keys.toString())
        }

    @Test
    fun `a key XML cannot carry is deleted by a single DELETE while the others stay in the batch`() =
        runTest {
            val fake = FakeS3()
            listOf("a.txt", "b\u0001c", "d.txt").forEach { fake.put(it, "x") }

            val answers = provider(fake).deleteMany(listOf(file("a.txt"), file("b\u0001c"), file("d.txt")))

            assertEquals(listOf(null, null, null), answers)
            assertEquals(1, fake.batchCalls())
            assertEquals(1, fake.requests.count { it.method == HttpMethod.Delete })
            assertTrue(fake.objects.isEmpty(), fake.objects.keys.toString())
        }

    @Test
    fun `a refused sign-in answers every item with the error after one request and sends no more`() =
        runTest {
            val fake = FakeS3()
            val keys = List(S3Api.MAX_BATCH_DELETE + 5) { "k$it.txt" }
            keys.forEach { fake.put(it, "x") }
            fake.failures += Triple({ r: FakeS3.Request -> r.method == HttpMethod.Post && r.query.containsKey("delete") }, 403, "InvalidAccessKeyId")

            val answers = provider(fake).deleteMany(keys.map(::file))

            assertTrue(answers.all { it is AuthenticationException }, answers.map { it?.javaClass?.simpleName }.distinct().toString())
            assertEquals(1, fake.requests.count { it.method == HttpMethod.Post || it.method == HttpMethod.Delete })
            assertEquals(keys.size, fake.objects.size)
        }
}
