package org.krost.unidrive.internxt

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The write ladder's default (retryOnTransient without retryServerErrors) retries only 429/503: a
 * 500/502/504 can come from a gateway whose origin already committed the write, and repeating a
 * create that makes a second file must not blind-fire. The calls whose repeat is reconciled or writes
 * the same bytes keep the full set: the two permanent deletes (a repeat's 404 is already-gone), the two
 * PUT overwrites, the trash (a 400 that follows a 5xx of the same call means the earlier attempt
 * committed), and the two folder creates — their repeat's 409 is adopted by the caller's
 * createFolderPastTrashLag, which takes the one live folder of the name (#1209). The by-uuid renames and
 * moves re-apply the same end state (#1210, see InternxtMoveRenameRetryTest). Only the file create
 * still defers a 500/502/504 to the caller's reconcile.
 */
class InternxtWriteLadderRetryTest {
    private fun service(engine: MockEngine): InternxtApiService =
        InternxtApiService(
            InternxtConfig(credentialProtector = null),
            { _, _ ->
                org.krost.unidrive.internxt.model.InternxtCredentials(
                    jwt = "test-jwt",
                    mnemonic = "test-mnemonic",
                    rootFolderId = "test-root",
                    email = "test@example.invalid",
                    bridgeUser = "bridge-user",
                    bridgeUserId = "bridge-secret",
                    bucket = "test-bucket",
                )
            },
            httpClient = io.ktor.client.HttpClient(engine),
        )

    private suspend fun trashAgainst(vararg statuses: HttpStatusCode): Pair<Result<Unit>, Int> {
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        val engine =
            MockEngine { request ->
                assertTrue(request.url.toString().endsWith("/storage/trash/add"), request.url.toString())
                val status = statuses[minOf(requests.getAndIncrement(), statuses.size - 1)]
                if (status == HttpStatusCode.OK) {
                    respond("{}", status, headersOf("Content-Type", "application/json"))
                } else {
                    respond(
                        """{"statusCode":${status.value},"message":"x"}""",
                        status,
                        headersOf("Content-Type", "application/json"),
                    )
                }
            }
        val api = service(engine)
        try {
            val result = runCatching { api.trashItems(listOf("file-uuid-1" to "file")) }
            return result to requests.get()
        } finally {
            api.close()
        }
    }

    // The routine delete has no reconcile behind it, so a trash retries a 500/502/504 like the deletes do.
    @Test
    fun `trashItems retries a 502 and succeeds on the second attempt`() =
        runTest {
            val (result, requests) = trashAgainst(HttpStatusCode.BadGateway, HttpStatusCode.OK)
            assertTrue(result.isSuccess, "the retry answered 200: $result")
            assertEquals(2, requests, "the trash POST was repeated once")
        }

    // A 502 whose origin committed the trash, then the answer a repeat gets (400: the items are already in the bin).
    // That 400 follows a 5xx of the same call, so it means "an earlier attempt committed": the trash succeeded.
    @Test
    fun `trashItems treats a 400 after a 502 of the same call as already trashed`() =
        runTest {
            val (result, requests) = trashAgainst(HttpStatusCode.BadGateway, HttpStatusCode.BadRequest)
            assertTrue(result.isSuccess, "a 400 after a 5xx is the committed first attempt: $result")
            assertEquals(2, requests)
        }

    @Test
    fun `trashItems treats a 400 after a 500 and after a 504 as already trashed`() =
        runTest {
            for (first in listOf(HttpStatusCode.InternalServerError, HttpStatusCode.GatewayTimeout)) {
                val (result, requests) = trashAgainst(first, HttpStatusCode.BadRequest)
                assertTrue(result.isSuccess, "$first then 400: $result")
                assertEquals(2, requests)
            }
        }

    // A 400 on the first attempt is an invalid uuid, not a committed repeat: it still surfaces, unretried.
    @Test
    fun `trashItems still throws a 400 on the first attempt`() =
        runTest {
            val (result, requests) = trashAgainst(HttpStatusCode.BadRequest)
            val e = result.exceptionOrNull() as? InternxtApiException
            assertEquals(400, e?.statusCode, "the first-attempt 400 reaches the caller: $result")
            assertEquals(1, requests)
        }

    // A 503 or 429 is a refused answer that cannot have committed: retried as before, and a 400 after it is not
    // the committed case.
    @Test
    fun `trashItems retries a 503 and a 429 and a 400 after them still throws`() =
        runTest {
            for (first in listOf(HttpStatusCode.ServiceUnavailable, HttpStatusCode.TooManyRequests)) {
                val (ok, okRequests) = trashAgainst(first, HttpStatusCode.OK)
                assertTrue(ok.isSuccess, "$first then 200: $ok")
                assertEquals(2, okRequests)
                val (bad, badRequests) = trashAgainst(first, HttpStatusCode.BadRequest)
                assertEquals(400, (bad.exceptionOrNull() as? InternxtApiException)?.statusCode, "$first then 400: $bad")
                assertEquals(2, badRequests)
            }
        }

    // The PUT overwrite repeats its identical body in place — nothing can duplicate — so its 5xx are
    // still retried (retryServerErrors) and the second attempt answers the update.
    @Test
    fun `replaceFile still retries a 502 and answers the overwrite`() =
        runTest {
            val requests = java.util.concurrent.atomic.AtomicInteger(0)
            val engine =
                MockEngine { request ->
                    assertTrue(request.url.toString().endsWith("/drive/files/file-uuid-1"), request.url.toString())
                    assertEquals(io.ktor.http.HttpMethod.Put, request.method)
                    when (requests.incrementAndGet()) {
                        1 -> respond("", HttpStatusCode.BadGateway, headersOf("Content-Type", "text/plain"))
                        else -> respond(
                            """{"uuid":"file-uuid-1","size":"5"}""",
                            HttpStatusCode.OK,
                            headersOf("Content-Type", "application/json"),
                        )
                    }
                }
            val api = service(engine)
            try {
                val file = api.replaceFile("file-uuid-1", size = 5L, fileId = "bucket-entry-new")
                assertEquals("file-uuid-1", file.uuid)
                assertEquals(2, requests.get(), "the overwrite was retried once")
            } finally {
                api.close()
            }
        }

    // The delete reconciles its own repeat inside the call (a 404 is already-gone), so a 502 whose
    // origin committed the delete is retried and the repeat's 404 completes it as success.
    @Test
    fun `deleteFile still retries a 502 and accepts the repeat's already-gone answer`() =
        runTest {
            val requests = java.util.concurrent.atomic.AtomicInteger(0)
            val engine =
                MockEngine { request ->
                    assertTrue(request.url.toString().endsWith("/drive/files/file-uuid-1"), request.url.toString())
                    assertEquals(io.ktor.http.HttpMethod.Delete, request.method)
                    when (requests.incrementAndGet()) {
                        1 -> respond("", HttpStatusCode.BadGateway, headersOf("Content-Type", "text/plain"))
                        else -> respond("", HttpStatusCode.NotFound, headersOf("Content-Type", "text/plain"))
                    }
                }
            val api = service(engine)
            try {
                api.deleteFile("file-uuid-1")
                assertEquals(2, requests.get(), "the delete was retried once and answered already-gone")
            } finally {
                api.close()
            }
        }

    // #1209: the folder create retries the full transient set. A 500 and a 502 whose origins did not
    // commit are answered by the third attempt.
    @Test
    fun `create_folder_retries_server_errors_then_succeeds`() =
        runTest {
            val requests = java.util.concurrent.atomic.AtomicInteger(0)
            val engine =
                MockEngine { request ->
                    assertTrue(request.url.toString().endsWith("/drive/folders"), request.url.toString())
                    assertEquals(io.ktor.http.HttpMethod.Post, request.method)
                    when (requests.incrementAndGet()) {
                        1 -> respond("""{"statusCode":500,"message":"injected"}""", HttpStatusCode.InternalServerError, headersOf("Content-Type", "application/json"))
                        2 -> respond("""{"statusCode":502,"message":"injected"}""", HttpStatusCode.BadGateway, headersOf("Content-Type", "application/json"))
                        else -> respond("""{"uuid":"folder-new","plainName":"Ladder"}""", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                    }
                }
            val api = service(engine)
            try {
                val folder = api.createFolder("parent-uuid", "Ladder", "enc-name")
                assertEquals("folder-new", folder.uuid)
                assertEquals(3, requests.get(), "both 5xx were retried")
            } finally {
                api.close()
            }
        }

    // #1209: a 502 whose origin DID commit the create, then the answer a repeat gets for the committed
    // name (409). The caller's ladder adopts the one live folder of that name: the create succeeds with
    // the committed folder, no error. If the ladder loses retryServerErrors, the 502 surfaces instead.
    @Test
    fun `create_folder_committed_then_502_adopts_on_409`() =
        runTest {
            val tmp = org.krost.unidrive.testing.TestScratch.directory("ud-create-ladder-")
            try {
                val requests = java.util.concurrent.atomic.AtomicInteger(0)
                val engine =
                    MockEngine { request ->
                        val path = request.url.encodedPath
                        when {
                            request.method == io.ktor.http.HttpMethod.Post && path.endsWith("/drive/folders") ->
                                when (requests.incrementAndGet()) {
                                    // The origin committed the folder, the gateway lost the answer.
                                    1 -> respond("""{"statusCode":502,"message":"injected"}""", HttpStatusCode.BadGateway, headersOf("Content-Type", "application/json"))
                                    // The repeat finds the committed name.
                                    else -> respond("""{"message":"Folder already exists","statusCode":409}""", HttpStatusCode.Conflict, headersOf("Content-Type", "application/json"))
                                }
                            request.method == io.ktor.http.HttpMethod.Get && path == "/drive/folders/content/root-folder-uuid" ->
                                respond(
                                    """{"children":[{"uuid":"folder-committed","plainName":"Adopted","parentUuid":"root-folder-uuid","status":"EXISTS"}],"files":[]}""",
                                    HttpStatusCode.OK,
                                    headersOf("Content-Type", "application/json"),
                                )
                            else -> error("unexpected request: ${request.method.value} $path")
                        }
                    }
                val provider = rootedInternxtProvider(tmp, engine)
                try {
                    val item = provider.createFolder("/Adopted")
                    assertEquals("folder-committed", item.id, "the committed folder is adopted, not re-created")
                    assertEquals(2, requests.get(), "the create was retried once after the 502")
                } finally {
                    provider.close()
                }
            } finally {
                tmp.toFile().deleteRecursively()
            }
        }

    // #1209 baseline: a non-retryable answer (a 400 or a first-attempt 409) surfaces unretried — the
    // widened set of the folder creates must not swallow permanent refusals.
    @Test
    fun `create_folder_permament_4xx_fails_fast`() =
        runTest {
            for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.Conflict)) {
                val requests = java.util.concurrent.atomic.AtomicInteger(0)
                val engine =
                    MockEngine { request ->
                        assertTrue(request.url.toString().endsWith("/drive/folders"), request.url.toString())
                        requests.incrementAndGet()
                        respond(
                            """{"statusCode":${status.value},"message":"injected"}""",
                            status,
                            headersOf("Content-Type", "application/json"),
                        )
                    }
                val api = service(engine)
                try {
                    val e = assertFailsWith<InternxtApiException> { api.createFolder("parent-uuid", "Ladder", "enc-name") }
                    assertEquals(status.value, e.statusCode, "$status surfaces as itself")
                    assertEquals(1, requests.get(), "$status is answered once, never retried")
                } finally {
                    api.close()
                }
            }
        }

    // #1209: the bulk create carries the same ladder — a 502 that did not commit is retried and the
    // second attempt answers the batch.
    @Test
    fun `createFoldersBatch retries a 502 and answers the batch`() =
        runTest {
            val requests = java.util.concurrent.atomic.AtomicInteger(0)
            val engine =
                MockEngine { request ->
                    assertTrue(request.url.toString().endsWith("/drive/folders"), request.url.toString())
                    assertEquals(io.ktor.http.HttpMethod.Post, request.method)
                    when (requests.incrementAndGet()) {
                        1 -> respond("""{"statusCode":502,"message":"injected"}""", HttpStatusCode.BadGateway, headersOf("Content-Type", "application/json"))
                        else -> respond(
                            """{"result":[{"uuid":"folder-b1","plainName":"B1"},{"uuid":"folder-b2","plainName":"B2"}]}""",
                            HttpStatusCode.OK,
                            headersOf("Content-Type", "application/json"),
                        )
                    }
                }
            val api = service(engine)
            try {
                val folders = api.createFoldersBatch("parent-uuid", listOf("B1" to "enc-1", "B2" to "enc-2"))
                assertEquals(listOf("folder-b1", "folder-b2"), folders.map { it.uuid })
                assertEquals(2, requests.get(), "the batch was retried once")
            } finally {
                api.close()
            }
        }
}
