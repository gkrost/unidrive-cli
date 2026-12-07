package org.krost.unidrive.internxt

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.TrashItem
import org.krost.unidrive.http.HttpRetryBudget
import org.krost.unidrive.internxt.model.InternxtCredentials
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail

/**
 * The one replay of a trash purge's delete that needs no fresh listing: a 401. The server refused that request before it
 * acted on it, so the delete is sent again with a refreshed token (`withAuthRetry`), behind the same listing; a second 401
 * reaches the caller. Every other re-send lists the trash first (InternxtTrashTest).
 */
class InternxtTrashPurgeAuthTest {
    private val credentialCalls = mutableListOf<Pair<Boolean, String?>>() // forceRefresh to the rejected jwt
    private var listings = 0
    private val sentJwts = mutableListOf<String?>()

    private fun service(deleteStatuses: ArrayDeque<Int>) =
        InternxtApiService(
            InternxtConfig(credentialProtector = null),
            credentialsProvider = { force, rejected ->
                credentialCalls.add(force to rejected)
                InternxtCredentials(jwt = "jwt-${credentialCalls.size}", mnemonic = "m", rootFolderId = "root", email = "test@example.invalid")
            },
            driveBudget = HttpRetryBudget(maxConcurrency = 2, minSpacingMs = 0, stormSpacingMs = 0),
            httpClient =
                HttpClient(
                    MockEngine { request ->
                        if (request.method != HttpMethod.Delete || request.url.encodedPath != "/drive/storage/trash") {
                            fail("unexpected request: ${request.method.value} ${request.url.encodedPath}")
                        }
                        sentJwts.add(request.headers[HttpHeaders.Authorization])
                        val status = deleteStatuses.removeFirst()
                        respond(if (status == 202) "" else """{"statusCode":$status,"message":"x"}""", HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
                    },
                ),
        )

    private val items = listOf(TrashItem(id = "file-1", isFolder = false, name = "a"), TrashItem(id = "folder-1", isFolder = true, name = "b"))

    private val listTrash: suspend () -> List<TrashItem> = {
        listings++
        items
    }

    @Test
    fun `a 401 on the purge's delete is replayed once with a refreshed token, behind the same listing`() =
        runTest {
            val outcome = purgeInternxtTrashItems(service(ArrayDeque(listOf(401, 202))), items, listTrash)
            assertEquals(1, listings, "the replay of a refused 401 needs no new listing")
            assertEquals(listOf<Pair<Boolean, String?>>(false to null, true to "jwt-1"), credentialCalls, "the second send asks for a refreshed token")
            assertEquals(listOf<String?>("Bearer jwt-1", "Bearer jwt-2"), sentJwts)
            assertEquals(items, outcome.purged)
        }

    @Test
    fun `a second 401 on the purge's delete reaches the caller and is not sent a third time`() =
        runTest {
            assertFailsWith<AuthenticationException> { purgeInternxtTrashItems(service(ArrayDeque(listOf(401, 401))), items, listTrash) }
            assertEquals(1, listings)
            assertEquals(2, sentJwts.size)
        }
}
