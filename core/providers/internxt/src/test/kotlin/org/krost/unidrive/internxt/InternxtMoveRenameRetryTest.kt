package org.krost.unidrive.internxt

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * #1210: the four by-uuid rename/move ops ride the write ladder's full transient set. The ladder repeats the
 * identical request — same uuid, same body — and a rename or move leaves the item's uuid live (only its
 * plainName/parent changes), so a repeat after a committed 5xx re-applies the same end state and answers 200:
 * nothing can duplicate (the [replaceFile] class), no in-call reconcile is needed. The issue's feared state —
 * "the repeat finds the source gone" — needs a path-based repeat; a repeat's 404 can only mean the item was
 * deleted between the attempts, and that 404 propagates as failure, not as a committed success.
 */
class InternxtMoveRenameRetryTest {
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

    // One op under test: the request the ladder makes, the call that drives it, and the committed answer's shape.
    private class OpSpec(
        val name: String,
        val method: HttpMethod,
        val pathSuffix: String,
        // The body the origin's committed answer carries (what the server already wrote).
        val committedBody: String,
        val checkCommitted: (Any) -> Unit,
        val call: suspend (InternxtApiService) -> Any,
    )

    private val ops =
        listOf(
            OpSpec(
                "renameFile",
                HttpMethod.Put,
                "/drive/files/file-uuid-1/meta",
                """{"uuid":"file-uuid-1","plainName":"Renamed","type":"txt"}""",
                { item ->
                    item as org.krost.unidrive.internxt.model.InternxtFile
                    assertEquals("file-uuid-1", item.uuid)
                    assertEquals("Renamed", item.plainName)
                },
                { api -> api.renameFile("file-uuid-1", plainName = "Renamed", type = "txt") },
            ),
            OpSpec(
                "renameFolder",
                HttpMethod.Put,
                "/drive/folders/folder-uuid-1/meta",
                """{"uuid":"folder-uuid-1","plainName":"Renamed"}""",
                { item ->
                    item as org.krost.unidrive.internxt.model.InternxtFolder
                    assertEquals("folder-uuid-1", item.uuid)
                    assertEquals("Renamed", item.plainName)
                },
                { api -> api.renameFolder("folder-uuid-1", plainName = "Renamed") },
            ),
            OpSpec(
                "moveFile",
                HttpMethod.Patch,
                "/drive/files/file-uuid-1",
                """{"uuid":"file-uuid-1","folderUuid":"dest-folder-uuid"}""",
                { item ->
                    item as org.krost.unidrive.internxt.model.InternxtFile
                    assertEquals("file-uuid-1", item.uuid)
                    assertEquals("dest-folder-uuid", item.folderUuid)
                },
                { api -> api.moveFile("file-uuid-1", "dest-folder-uuid") },
            ),
            OpSpec(
                "moveFolder",
                HttpMethod.Patch,
                "/drive/folders/folder-uuid-1",
                """{"uuid":"folder-uuid-1","parentUuid":"dest-folder-uuid"}""",
                { item ->
                    item as org.krost.unidrive.internxt.model.InternxtFolder
                    assertEquals("folder-uuid-1", item.uuid)
                    assertEquals("dest-folder-uuid", item.parentUuid)
                },
                { api -> api.moveFolder("folder-uuid-1", "dest-folder-uuid") },
            ),
        )

    // Answers [statuses] in attempt order, staying on the last status once the script runs out. Records every
    // request body so the tests can assert the ladder repeats the identical payload.
    private fun engineOf(
        spec: OpSpec,
        statuses: List<HttpStatusCode>,
    ): Triple<MockEngine, java.util.concurrent.atomic.AtomicInteger, MutableList<String>> {
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        val bodies = mutableListOf<String>()
        val engine =
            MockEngine { request ->
                assertEquals(spec.method, request.method, "${spec.name}: the op's method")
                assertTrue(request.url.toString().endsWith(spec.pathSuffix), "${spec.name}: ${request.url}")
                bodies += (request.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
                val status = statuses[minOf(requests.getAndIncrement(), statuses.size - 1)]
                if (status == HttpStatusCode.OK) {
                    respond(spec.committedBody, status, headersOf("Content-Type", "application/json"))
                } else {
                    respond(
                        """{"statusCode":${status.value},"message":"injected"}""",
                        status,
                        headersOf("Content-Type", "application/json"),
                    )
                }
            }
        return Triple(engine, requests, bodies)
    }

    // #1210, the hazard by name: a 502 whose origin already committed the write. The repeat sends the identical
    // body to the same uuid the rename/move left live and answers the committed state — the op succeeds with
    // that state, nothing duplicates, no reconcile needed.
    private fun committedThen502Succeeds(spec: OpSpec) =
        runTest {
            val (engine, requests, bodies) = engineOf(spec, listOf(HttpStatusCode.BadGateway, HttpStatusCode.OK))
            val api = service(engine)
            try {
                val item = spec.call(api)
                spec.checkCommitted(item)
                assertEquals(2, requests.get(), "${spec.name}: the committed 502 was retried once")
                assertTrue(bodies.size == 2 && bodies[0] == bodies[1] && bodies[0].isNotEmpty(),
                    "${spec.name}: the repeat is the identical by-uuid request: $bodies")
            } finally {
                api.close()
            }
        }

    @Test
    fun `rename_file_committed_then_502_succeeds_on_the_identical_repeat`() = committedThen502Succeeds(ops[0])

    @Test
    fun `rename_folder_committed_then_502_succeeds_on_the_identical_repeat`() = committedThen502Succeeds(ops[1])

    @Test
    fun `move_file_committed_then_502_succeeds_on_the_identical_repeat`() = committedThen502Succeeds(ops[2])

    @Test
    fun `move_folder_committed_then_502_succeeds_on_the_identical_repeat`() = committedThen502Succeeds(ops[3])

    // A 502 that did not commit is an outage: the ladder exhausts its three attempts and the 502 surfaces.
    @Test
    fun `uncommitted_502_storm_propagates_after_the_ladder_exhausts`() =
        runTest {
            for (spec in ops) {
                val (engine, requests, bodies) = engineOf(spec, listOf(HttpStatusCode.BadGateway))
                val api = service(engine)
                try {
                    val e = assertFailsWith<InternxtApiException> { spec.call(api) }
                    assertEquals(502, e.statusCode, "${spec.name}: the outage surfaces as itself")
                    assertEquals(3, requests.get(), "${spec.name}: three attempts, then the failure")
                    assertTrue(bodies.all { it == bodies.firstOrNull() && it.isNotEmpty() },
                        "${spec.name}: every attempt sends the identical body: $bodies")
                } finally {
                    api.close()
                }
            }
        }

    // #1210 baseline: a permanent refusal (bad request, already gone, name collision) surfaces on the first
    // attempt — the widened set must not retry 4xx.
    @Test
    fun `permanent_4xx_fails_fast_on_the_first_attempt`() =
        runTest {
            for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.NotFound, HttpStatusCode.Conflict)) {
                for (spec in ops) {
                    val (engine, requests, _) = engineOf(spec, listOf(status))
                    val api = service(engine)
                    try {
                        val e = assertFailsWith<InternxtApiException> { spec.call(api) }
                        assertEquals(status.value, e.statusCode, "${spec.name}: $status surfaces as itself")
                        assertEquals(1, requests.get(), "${spec.name}: $status is answered once, never retried")
                    } finally {
                        api.close()
                    }
                }
            }
        }

    // The issue's "502-then-404" case: unlike deleteFile's already-gone, a repeat's 404 is NOT a committed
    // success — a rename/move leaves the uuid live, so a repeat that misses it means the item was deleted
    // between the attempts, and that 404 propagates.
    @Test
    fun `a_repeat_404_after_a_502_propagates_as_gone_not_as_committed_success`() =
        runTest {
            for (spec in ops) {
                val (engine, requests, _) = engineOf(spec, listOf(HttpStatusCode.BadGateway, HttpStatusCode.NotFound))
                val api = service(engine)
                try {
                    val e = assertFailsWith<InternxtApiException> { spec.call(api) }
                    assertEquals(404, e.statusCode, "${spec.name}: the repeat's 404 surfaces, not a success")
                    assertEquals(2, requests.get(), "${spec.name}: the 502 was retried once, the 404 ended it")
                } finally {
                    api.close()
                }
            }
        }

    // The refused answers that cannot have committed keep their retry: 429 and 503 are inside the widened set.
    @Test
    fun `refused_429_and_503_still_retry_and_answer_the_update`() =
        runTest {
            for (first in listOf(HttpStatusCode.TooManyRequests, HttpStatusCode.ServiceUnavailable)) {
                for (spec in ops) {
                    val (engine, requests, _) = engineOf(spec, listOf(first, HttpStatusCode.OK))
                    val api = service(engine)
                    try {
                        val item = spec.call(api)
                        spec.checkCommitted(item)
                        assertEquals(2, requests.get(), "${spec.name}: $first was retried once")
                    } finally {
                        api.close()
                    }
                }
            }
        }
}
