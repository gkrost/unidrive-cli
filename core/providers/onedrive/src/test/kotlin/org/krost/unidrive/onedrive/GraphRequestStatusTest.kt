package org.krost.unidrive.onedrive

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
 * gkrost/unidrive-cli#1214: the Graph service can say what its own requests are doing - the calls in flight per
 * endpoint class, the free slots of its throttle budget, the totals since the client was made - which
 * daemon.status's `requests` object reports, the way the Internxt service has done since #74.
 */
class GraphRequestStatusTest {
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    private fun config() = OneDriveConfig(tokenPath = TestScratch.directory("onedrive-status"))

    private fun service(engine: MockEngine): GraphApiService =
        GraphApiService(config(), engine = engine, tokenProvider = { _, _ -> "test-token" })

    @Test
    fun `a drive call in flight shows under its class with its count`() =
        runBlocking {
            val entered = Channel<Unit>(1)
            val release = Channel<Unit>(1)
            val engine =
                MockEngine { _ ->
                    entered.send(Unit)
                    release.receive()
                    respond("""{"id":"d1","driveType":"personal"}""", HttpStatusCode.OK, json)
                }
            val service = service(engine)
            var parked: Job? = null
            try {
                // A request that fails before it reaches the mock must fail the test, not leave it waiting for the
                // mock's signal: the failure propagates out of the child, and the wait for the signal is bounded.
                parked = launch { service.getDrive() }
                withTimeout(10_000) { entered.receive() }

                val status = service.requestStatus()
                assertEquals(
                    listOf("GET /v1.0/me/drive"),
                    status.inFlight.map { it.endpointClass },
                    "the drive call is open under its class: ${status.inFlight}",
                )
                assertEquals(1, status.inFlight.single().count)
                assertTrue(status.inFlight.single().oldestMs >= 0, "the age of the oldest open call is reported")

                release.send(Unit)
                parked.join()
            } finally {
                parked?.cancel()
                service.close()
            }
        }

    @Test
    fun `an answered drive call leaves nothing in flight and counts once in the totals`() =
        runBlocking {
            val engine = MockEngine { _ -> respond("""{"id":"d1","driveType":"personal"}""", HttpStatusCode.OK, json) }
            val service = service(engine)
            try {
                service.getDrive()

                val status = service.requestStatus()
                assertTrue(status.inFlight.isEmpty(), "nothing stays in flight once the answer came: ${status.inFlight}")
                assertEquals(
                    mapOf("GET /v1.0/me/drive" to 1L),
                    status.totals,
                    "the attempt counts once since the client was made",
                )
            } finally {
                service.close()
            }
        }

    @Test
    fun `a refused drive call leaves nothing in flight and counts once in the totals`() =
        runBlocking {
            val engine = MockEngine { _ -> respond("boom", HttpStatusCode.InternalServerError, json) }
            val service = service(engine)
            try {
                val job = launch { runCatching { service.getDrive() } }
                job.join()

                val status = service.requestStatus()
                assertTrue(status.inFlight.isEmpty(), "a failed call closes its in-flight entry: ${status.inFlight}")
                assertEquals(
                    mapOf("GET /v1.0/me/drive" to 1L),
                    status.totals,
                    "the failed attempt counts in the totals",
                )
            } finally {
                service.close()
            }
        }

    @Test
    fun `an idle service has the graph budget whole and nothing in flight`() {
        val engine = MockEngine { _ -> respond("""{"id":"d1"}""", HttpStatusCode.OK, json) }
        val service = service(engine)
        try {
            val status = service.requestStatus()
            assertTrue(status.inFlight.isEmpty(), "no call, nothing in flight")
            assertEquals(mapOf("graph" to 8), status.freeSlots, "the budget as the constructor names it")
            assertEquals(mapOf("graph" to 0), status.reservedSlots, "no slot is reserved for user ops on this budget")
        } finally {
            service.close()
        }
    }

    @Test
    fun `the provider reports its service's status, and the daemon can feature-detect it`() {
        val service = GraphApiService(config(), engine = MockEngine { _ -> respond("""{"id":"d1"}""", HttpStatusCode.OK, json) }, tokenProvider = { _, _ -> "test-token" })
        val provider = OneDriveProvider(config(), graphApi = service)
        try {
            assertTrue(org.krost.unidrive.RequestStatusReporting::class.java.isInstance(provider), "the daemon feature-detects the surface on the provider")
            assertEquals(service.requestStatus(), provider.requestStatus(), "the provider answers with its service's reading")
        } finally {
            provider.close()
        }
    }
}
