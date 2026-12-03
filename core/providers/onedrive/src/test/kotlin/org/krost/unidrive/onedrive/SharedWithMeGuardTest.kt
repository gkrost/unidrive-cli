package org.krost.unidrive.onedrive

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CapabilityResult
import org.krost.unidrive.DeltaPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #1247: the retired `GET /me/drive/sharedWithMe` (probe 2026-12-02: HTTP 200 with an empty value
 * array) must never become local deletions of shared items. An answer that cannot be read as
 * authoritative — an error, or an empty listing after a walk that delivered shared items — is
 * "unknown", not "unshared": the walk goes on, no shared item or tombstone flows, and the ids
 * shared rows are held by their id prefix ([DeltaPage.heldIdPrefixes]), which the engine's absence
 * sweep (detectMissingAfterFullSync) keeps instead of deleting, also in a fresh process.
 */
class SharedWithMeGuardTest {
    private fun sharedItem(id: String): String =
        """{"id":"stub-$id","name":"n-$id","size":10,"remoteItem":{"id":"r-$id","parentReference":{"driveId":"d-$id"},"file":{"mimeType":"text/plain"}}}"""

    private fun page(items: List<String>): String = """{"value":[${items.joinToString(",")}]}"""

    private fun serviceWith(engine: MockEngine): GraphApiService =
        GraphApiService(
            config = OneDriveConfig(),
            httpClient = HttpClient(engine),
            tokenProvider = { _, _ -> "test-token" },
        )

    private fun providerWith(engine: MockEngine): OneDriveProvider =
        OneDriveProvider(OneDriveConfig(includeShared = true), graphApi = serviceWith(engine))

    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    // One delta page per walk, ending on a deltaLink: the walk's last page is where the shared set is read.
    private val deltaPage = """{"value":[],"@odata.deltaLink":"https://graph.microsoft.com/v1.0/me/drive/root/delta?token=T"}"""

    private suspend fun twoWalks(provider: OneDriveProvider): Pair<DeltaPage, DeltaPage> {
        val first = assertIs<CapabilityResult.Success<DeltaPage>>(provider.deltaWithShared(null)).value
        val second = assertIs<CapabilityResult.Success<DeltaPage>>(provider.deltaWithShared(first.cursor)).value
        return first to second
    }

    @Test
    fun `sharedWithMe answering empty after a walk that delivered shared items holds them instead of deleting`() =
        runTest {
            var sharedCalls = 0
            val engine =
                MockEngine { request ->
                    if (request.url.toString().contains("sharedWithMe")) {
                        sharedCalls++
                        if (sharedCalls == 1) respond(page(listOf(sharedItem("s1"))), HttpStatusCode.OK, json) else respond("""{"value":[]}""", HttpStatusCode.OK, json)
                    } else {
                        respond(deltaPage, HttpStatusCode.OK, json)
                    }
                }
            val provider = providerWith(engine)

            val (first, second) = twoWalks(provider)

            assertEquals(listOf("shared:d-s1:r-s1"), first.items.map { it.id })
            assertTrue(second.items.none { it.id == "shared:d-s1:r-s1" }, "an empty listing must not flow as an unshared verdict")
            assertTrue(second.items.none { it.deleted }, "no tombstone flows: an empty listing is unknown, not a deletion")
            assertEquals(setOf(SharedItemId.PREFIX), second.heldIdPrefixes, "every shared row is held by its id prefix for the absence sweep")
            assertEquals(2, sharedCalls)
            provider.close()
        }

    @Test
    fun `sharedWithMe answering an error after a walk that delivered shared items keeps the walk alive and holds them`() =
        runTest {
            var sharedCalls = 0
            val engine =
                MockEngine { request ->
                    if (request.url.toString().contains("sharedWithMe")) {
                        sharedCalls++
                        if (sharedCalls == 1) {
                            respond(page(listOf(sharedItem("s1"))), HttpStatusCode.OK, json)
                        } else {
                            respond("""{"error":{"code":"ApiNotAvailable","message":"endpoint retired"}}""", HttpStatusCode.InternalServerError, json)
                        }
                    } else {
                        respond(deltaPage, HttpStatusCode.OK, json)
                    }
                }
            val provider = providerWith(engine)

            val (first, second) = twoWalks(provider)

            assertEquals(listOf("shared:d-s1:r-s1"), first.items.map { it.id })
            assertTrue(second.items.none { it.deleted }, "no tombstone flows: a failed listing is unknown, not a deletion")
            assertTrue(second.items.none { it.id == "shared:d-s1:r-s1" }, "no shared item flows on the failed listing")
            assertEquals(setOf(SharedItemId.PREFIX), second.heldIdPrefixes, "every shared row is held by its id prefix for the absence sweep")
            assertEquals(2, sharedCalls, "the walk must not fail on the shared listing's error")
            provider.close()
        }

    @Test
    fun `a fresh process whose first full walk gets an empty listing holds the shared rows`() =
        runTest {
            val engine =
                MockEngine { request ->
                    if (request.url.toString().contains("sharedWithMe")) respond("""{"value":[]}""", HttpStatusCode.OK, json) else respond(deltaPage, HttpStatusCode.OK, json)
                }
            val provider = providerWith(engine)

            val page = assertIs<CapabilityResult.Success<DeltaPage>>(provider.deltaWithShared(null)).value

            assertTrue(page.items.isEmpty())
            assertEquals(setOf(SharedItemId.PREFIX), page.heldIdPrefixes, "nothing was delivered before, and the shared rows are still held")
            provider.close()
        }

    @Test
    fun `a page before the last neither reads the shared listing nor holds anything`() =
        runTest {
            var sharedCalls = 0
            val engine =
                MockEngine { request ->
                    when {
                        request.url.toString().contains("sharedWithMe") -> {
                            sharedCalls++
                            respond("""{"value":[]}""", HttpStatusCode.OK, json)
                        }
                        else -> respond("""{"value":[],"@odata.nextLink":"https://graph.microsoft.com/v1.0/me/drive/root/delta?token=N"}""", HttpStatusCode.OK, json)
                    }
                }
            val provider = providerWith(engine)

            val page = assertIs<CapabilityResult.Success<DeltaPage>>(provider.deltaWithShared(null)).value

            assertTrue(page.hasMore)
            assertEquals(emptySet<String>(), page.heldIdPrefixes, "only the walk's last page speaks for the shared set")
            assertEquals(0, sharedCalls)
            provider.close()
        }

    @Test
    fun `a normal non-empty sharedWithMe still appends the shared items and names nothing unreachable`() =
        runTest {
            var sharedCalls = 0
            val engine =
                MockEngine { request ->
                    if (request.url.toString().contains("sharedWithMe")) {
                        sharedCalls++
                        respond(page(listOf(sharedItem("s1"))), HttpStatusCode.OK, json)
                    } else {
                        respond(deltaPage, HttpStatusCode.OK, json)
                    }
                }
            val provider = providerWith(engine)

            val (first, second) = twoWalks(provider)

            assertEquals(listOf("shared:d-s1:r-s1"), first.items.map { it.id })
            assertEquals(listOf("shared:d-s1:r-s1"), second.items.map { it.id }, "the shared set still appends as before")
            assertEquals(emptySet<String>(), second.heldIdPrefixes, "a readable listing holds nothing")
            assertEquals(2, sharedCalls)
            provider.close()
        }
}
