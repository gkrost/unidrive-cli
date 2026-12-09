package org.krost.unidrive.s3

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/**
 * gkrost/unidrive-cli#1214: the S3 api can say what its own requests are doing - the calls in flight per endpoint
 * class, the free slots of its throttle budget, the totals since the client was made - which daemon.status's
 * `requests` object reports, the way the Internxt service has done since #74.
 */
class S3RequestStatusTest {
    private val xml = headersOf(HttpHeaders.ContentType, "application/xml")

    private fun config() =
        S3Config("b", "us-east-1", "http://localhost:9000", "AK", "SK", TestScratch.directory("s3-status"))

    private fun api(engine: MockEngine): S3Api = S3Api(config(), engine = engine)

    @Test
    fun `a listing in flight shows under its class with its count`() =
        runBlocking {
            val entered = Channel<Unit>(1)
            val release = Channel<Unit>(1)
            val engine =
                MockEngine { _ ->
                    entered.send(Unit)
                    release.receive()
                    respond("<ListBucketResult></ListBucketResult>", HttpStatusCode.OK, xml)
                }
            val api = api(engine)
            var parked: Job? = null
            try {
                // A request that fails before it reaches the mock must fail the test, not leave it waiting for the
                // mock's signal: the failure propagates out of the child, and the wait for the signal is bounded.
                parked = launch { api.list("") }
                withTimeout(10_000) { entered.receive() }

                val status = api.requestStatus()
                assertEquals(
                    listOf("GET /{id}"),
                    status.inFlight.map { it.endpointClass },
                    "the listing is open under its class (the bucket is data): ${status.inFlight}",
                )
                assertEquals(1, status.inFlight.single().count)
                assertTrue(status.inFlight.single().oldestMs >= 0, "the age of the oldest open call is reported")

                release.send(Unit)
                parked.join()
            } finally {
                parked?.cancel()
                api.close()
            }
        }

    @Test
    fun `an answered listing leaves nothing in flight and counts once in the totals`() =
        runBlocking {
            val api = api(MockEngine { _ -> respond("<ListBucketResult></ListBucketResult>", HttpStatusCode.OK, xml) })
            try {
                api.list("")

                val status = api.requestStatus()
                assertTrue(status.inFlight.isEmpty(), "nothing stays in flight once the answer came: ${status.inFlight}")
                assertEquals(mapOf("GET /{id}" to 1L), status.totals, "the attempt counts once since the client was made")
            } finally {
                api.close()
            }
        }

    @Test
    fun `a refused listing leaves nothing in flight and counts once in the totals`() =
        runBlocking {
            val body = "<Error><Code>NoSuchBucket</Code><Message>none</Message></Error>"
            val api = api(MockEngine { _ -> respond(body, HttpStatusCode.NotFound, xml) })
            try {
                val job = launch { runCatching { api.list("") } }
                job.join()

                val status = api.requestStatus()
                assertTrue(status.inFlight.isEmpty(), "a failed call closes its in-flight entry: ${status.inFlight}")
                assertEquals(mapOf("GET /{id}" to 1L), status.totals, "the failed attempt counts in the totals")
            } finally {
                api.close()
            }
        }

    @Test
    fun `an idle api has the s3 budget whole and nothing in flight`() {
        val api = api(MockEngine { _ -> respond("<ListBucketResult></ListBucketResult>", HttpStatusCode.OK, xml) })
        try {
            val status = api.requestStatus()
            assertTrue(status.inFlight.isEmpty(), "no call, nothing in flight")
            assertEquals(mapOf("s3" to S3Api.MAX_CONCURRENCY), status.freeSlots, "the budget as the constructor names it")
            assertEquals(mapOf("s3" to 0), status.reservedSlots, "no slot is reserved for user ops on this budget")
        } finally {
            api.close()
        }
    }

    @Test
    fun `the provider reports its api's status, and the daemon can feature-detect it`() {
        val provider =
            S3Provider(config(), MockEngine { _ -> respond("<ListBucketResult></ListBucketResult>", HttpStatusCode.OK, xml) })
        try {
            assertTrue(org.krost.unidrive.RequestStatusReporting::class.java.isInstance(provider), "the daemon feature-detects the surface on the provider")
            assertEquals(provider.api.requestStatus(), provider.requestStatus(), "the provider answers with its api's reading")
        } finally {
            provider.close()
        }
    }
}
