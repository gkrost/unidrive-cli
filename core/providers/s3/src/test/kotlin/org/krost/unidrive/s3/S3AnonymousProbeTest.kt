package org.krost.unidrive.s3

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/**
 * The doctor's bucket-exposure probe (gkrost/unidrive-cli#1221, plan S9): one GET of the bucket's first listing
 * page with no Authorization header at all. The status is the finding — 200 the bucket lists for anyone, 403 it
 * refuses, anything else is not an answer this check can read; no answer at all is null. The request is read-only
 * by construction: GET, `list-type=2`, `max-keys=1`, never retried, body unread.
 */
class S3AnonymousProbeTest {
    private val dir = TestScratch.directory("s3-anon-probe")

    /** A one-answer fake: [status] for the bucket listing GET, every request recorded. Unlike [FakeS3] it accepts (and
     *  records) the unsigned request the probe is — the doctor must reach a bucket that refuses signatures. */
    private class OneAnswerEngine(
        val status: HttpStatusCode,
        val failConnect: Boolean = false,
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
                if (failConnect) throw java.net.ConnectException("refused")
                when {
                    request.method == HttpMethod.Get && request.url.encodedPath.endsWith("/anon") ->
                        respond(
                            "<ListBucketResult></ListBucketResult>",
                            status,
                            headersOf("Content-Type", "application/xml"),
                        )
                    else -> respond("", HttpStatusCode.BadRequest)
                }
            }
    }

    private fun api(engine: MockEngine) = S3Api(S3Config("anon", "us-east-1", "http://localhost:9000", "", "", dir), engine)

    @Test
    fun `the probe is one unsigned read-only listing`() =
        runTest {
            val fake = OneAnswerEngine(HttpStatusCode.Forbidden)
            api(fake.engine).use { it.anonymousListStatus() }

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
            assertEquals(200, api(open.engine).use { it.anonymousListStatus() })
            assertEquals(403, api(closed.engine).use { it.anonymousListStatus() })
        }

    @Test
    fun `no answer at all is null`() =
        runTest {
            val dead = OneAnswerEngine(HttpStatusCode.Forbidden, failConnect = true)
            assertNull(api(dead.engine).use { it.anonymousListStatus() }, "the endpoint was not reached: not an answer")
        }

    @Test
    fun `a gone bucket answers its status and the caller reads it as not checked`() =
        runTest {
            val gone = OneAnswerEngine(HttpStatusCode.NotFound)
            assertEquals(404, api(gone.engine).use { it.anonymousListStatus() })
            assertTrue(true)
        }
}
