package org.krost.unidrive.s3

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import org.krost.unidrive.testing.TestScratch

/**
 * The doctor's bucket-exposure probe (gkrost/unidrive-cli#1221, plan S9): one GET of the bucket's first listing
 * page with no Authorization header at all. The status is the finding — 200 the bucket lists for anyone, 403 it
 * refuses, anything else is not an answer this check can read; [S3Api.anonymousProbe] answers null when the
 * endpoint was not reached at all. The request is read-only by construction: GET, `list-type=2`, `max-keys=1`,
 * never retried, body unread.
 */
class S3AnonymousProbeTest {
    private val dir = TestScratch.directory("s3-anon-probe")

    /** A one-answer fake: [status] for the bucket listing GET, every request recorded. Unlike [FakeS3] it accepts (and
     *  records) the unsigned request the probe is — the doctor must reach a bucket that refuses signatures. */
    private class OneAnswerEngine(
        val status: HttpStatusCode,
        val headers: Map<String, String> = emptyMap(),
        val failConnect: Boolean = false,
        val holdUntil: CompletableDeferred<Unit>? = null,
    ) {
        class Seen(
            val method: HttpMethod,
            val path: String,
            val query: Map<String, String>,
            val hasAuthorization: Boolean,
        )

        val seen = java.util.concurrent.CopyOnWriteArrayList<Seen>()

        val engine =
            MockEngine { request ->
                seen += Seen(
                    request.method,
                    request.url.encodedPath,
                    request.url.parameters.entries().associate { it.key to it.value.first() },
                    request.headers["Authorization"] != null,
                )
                holdUntil?.await()
                if (failConnect) throw java.net.ConnectException("refused")
                when {
                    request.method == HttpMethod.Get && request.url.encodedPath.endsWith("/anon") ->
                        respond(
                            "<ListBucketResult></ListBucketResult>",
                            status,
                            headersOf(*(headers.map { (k, v) -> k to listOf(v) }.toTypedArray())),
                        )
                    request.method == HttpMethod.Head && request.url.encodedPath.endsWith("/anon/docs/a%20b.txt") ->
                        respond("", status, headersOf(*(headers.map { (k, v) -> k to listOf(v) }.toTypedArray())))
                    else -> respond("", HttpStatusCode.BadRequest)
                }
            }
    }

    private fun api(engine: MockEngine) = S3Api(S3Config("anon", "us-east-1", "http://localhost:9000", "", "", dir), engine)

    @Test
    fun `the probe is one unsigned read-only listing`() =
        runTest {
            val fake = OneAnswerEngine(HttpStatusCode.Forbidden)
            api(fake.engine).use { it.anonymousProbe() }

            val probe = fake.seen.single()
            assertEquals(HttpMethod.Get, probe.method, "read-only: the probe is a GET")
            assertEquals(false, probe.hasAuthorization, "the probe carries no credentials at all")
            assertEquals("2", probe.query["list-type"])
            assertEquals("1", probe.query["max-keys"], "one key is all the answer the status needs")
        }

    @Test
    fun `an open bucket answers 200 and a refusing one 403`() =
        runTest {
            val open = OneAnswerEngine(HttpStatusCode.OK)
            val closed = OneAnswerEngine(HttpStatusCode.Forbidden)
            assertEquals(200, api(open.engine).use { it.anonymousProbe() }?.status)
            assertEquals(403, api(closed.engine).use { it.anonymousProbe() }?.status)
        }

    @Test
    fun `no answer at all is null`() =
        runTest {
            val dead = OneAnswerEngine(HttpStatusCode.Forbidden, failConnect = true)
            assertNull(api(dead.engine).use { it.anonymousProbe() }, "the endpoint was not reached: not an answer")
        }

    @Test
    fun `a 404 passes through`() =
        runTest {
            val gone = OneAnswerEngine(HttpStatusCode.NotFound)
            assertEquals(404, api(gone.engine).use { it.anonymousProbe() }?.status)
        }

    @Test
    fun `a redirect names the bucket region it names`() =
        runTest {
            // AWS answers a wrong-region request 301 PermanentRedirect with x-amz-bucket-region: a real
            // misconfiguration hint the doctor's wording carries (review of cli#1232).
            val moved = OneAnswerEngine(HttpStatusCode.fromValue(301), headers = mapOf("x-amz-bucket-region" to "fr-par"))
            val answer = api(moved.engine).use { it.anonymousProbe() }
            assertEquals(301, answer?.status)
            assertEquals("fr-par", answer?.bucketRegion)
        }

    @Test
    fun `cancellation is not swallowed by the probe`() =
        runTest {
            // The doctor's timeout guard cancels the request; the probe must let it through instead of
            // answering "unreachable" (null) from inside a cancelled scope (review of cli#1232, nit 1).
            val held = CompletableDeferred<Unit>()
            val fake = OneAnswerEngine(HttpStatusCode.OK, holdUntil = held)
            val deferred =
                async(Dispatchers.Default) {
                    api(fake.engine).use { it.anonymousProbe() }
                }
            // UNDISPATCHED-like: let the request reach its suspension, then cancel inside it.
            while (fake.seen.isEmpty()) kotlinx.coroutines.delay(1)
            deferred.cancel()
            held.complete(Unit)
            assertFailsWith<CancellationException> { deferred.await() }
        }

    // ──── The object probe (gkrost/unidrive-cli#1233): one unsigned HEAD of a known key ────

    @Test
    fun `the object probe is one unsigned HEAD of the key and nothing else`() =
        runTest {
            val fake = OneAnswerEngine(HttpStatusCode.Forbidden)
            api(fake.engine).use { it.anonymousObjectHead("docs/a b.txt") }

            val probe = fake.seen.single()
            assertEquals(HttpMethod.Head, probe.method, "read-only: the probe is a HEAD")
            assertEquals(false, probe.hasAuthorization, "the probe carries no credentials at all")
            assertEquals("/anon/docs/a%20b.txt", probe.path, "the key is encoded as a signed request would")
            assertEquals(emptyMap(), probe.query, "no listing, no query")
        }

    @Test
    fun `a readable object answers 200 and a refusing bucket 403 or 404`() =
        runTest {
            assertEquals(200, api(OneAnswerEngine(HttpStatusCode.OK).engine).use { it.anonymousObjectHead("docs/a b.txt") }?.status)
            assertEquals(403, api(OneAnswerEngine(HttpStatusCode.Forbidden).engine).use { it.anonymousObjectHead("docs/a b.txt") }?.status)
            assertEquals(404, api(OneAnswerEngine(HttpStatusCode.NotFound).engine).use { it.anonymousObjectHead("docs/a b.txt") }?.status)
        }

    @Test
    fun `the object probe answers null when the endpoint is not reached`() =
        runTest {
            val dead = OneAnswerEngine(HttpStatusCode.OK, failConnect = true)
            assertNull(api(dead.engine).use { it.anonymousObjectHead("docs/a b.txt") })
        }

    @Test
    fun `cancellation is not swallowed by the object probe`() =
        runTest {
            val held = CompletableDeferred<Unit>()
            val fake = OneAnswerEngine(HttpStatusCode.OK, holdUntil = held)
            val deferred = async(Dispatchers.Default) { api(fake.engine).use { it.anonymousObjectHead("docs/a b.txt") } }
            val giveUp = System.nanoTime() + 5_000_000_000L
            while (fake.seen.isEmpty() && System.nanoTime() < giveUp) kotlinx.coroutines.delay(1)
            assertEquals(1, fake.seen.size, "the request reached the engine")
            deferred.cancel()
            held.complete(Unit)
            assertFailsWith<CancellationException> { deferred.await() }
        }
}
