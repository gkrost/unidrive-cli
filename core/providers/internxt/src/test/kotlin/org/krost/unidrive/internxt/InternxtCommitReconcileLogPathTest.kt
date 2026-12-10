package org.krost.unidrive.internxt

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.PermanentUploadFailureException
import org.krost.unidrive.io.LogPath
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1161 slice S7 (internxt group): the finishUpload reconciliation WARNs (the `FinishUploadIdempotency` logger) name
 * the file's plain name through `LogPath.of(...)` and never in clear, and carry no exception message text; the clear
 * name and the message sit on the DEBUG twin. The folder uuid and the file ids are opaque remote ids and stay.
 */
class InternxtCommitReconcileLogPathTest {
    private val ourIndex = "11".repeat(32)
    private val foreignIndex = "22".repeat(32)
    private val startedAt: java.time.Instant = java.time.Instant.parse("2026-05-18T10:00:00Z")
    // Not hex: the WARN names the file by LogPath's hex hash, whose per-run key can make it contain any hex pair ("db" was
    // in "85db3e1e01ee"), so a hex name would fail "the clear name is not in the WARN" at random.
    private val plainName = "zq"
    private val missingUploadsBody =
        """{"statusCode":409,"message":"MissingUploadsError: shard upload missing for finish","error":"Conflict"}"""
    private val lostResponseMsg = "Failed to parse HTTP response: the server prematurely closed the connection"

    private enum class Finish { MISSING_UPLOADS_409, LOST_RESPONSE }

    private class Calls {
        val finish = AtomicInteger(0)
        val listing = AtomicInteger(0)
        val bridgeInfo = AtomicInteger(0)
    }

    private fun listingWith(vararg rows: Pair<String, java.time.Instant>): String =
        rows.joinToString(prefix = """{"children":[],"files":[""", postfix = "]}") { (fileId, created) ->
            """{"uuid":"uuid-$fileId","fileId":"$fileId","plainName":"$plainName","type":"bin","size":"1024",""" +
                """"bucket":"test-bucket","status":"EXISTS","creationTime":"$created"}"""
        }

    private fun engine(
        calls: Calls,
        finish: Finish,
        listingBody: String,
        bridgeIndexByFileId: Map<String, String>,
        listingFault: HttpStatusCode? = null,
    ) = MockEngine { request ->
        val url = request.url.toString()
        val json = headersOf("Content-Type", "application/json")
        when {
            url.contains("/v2/buckets/") && url.endsWith("/files/finish") -> {
                calls.finish.incrementAndGet()
                when (finish) {
                    Finish.MISSING_UPLOADS_409 -> respond(missingUploadsBody, HttpStatusCode.Conflict, json)
                    Finish.LOST_RESPONSE -> throw java.io.IOException(lostResponseMsg)
                }
            }
            listingFault != null && url.contains("/folders/content/folder-uuid-1") -> {
                calls.listing.incrementAndGet()
                respond("""{"statusCode":${listingFault.value},"message":"listing broke (injected)"}""", listingFault, json)
            }
            url.contains("/folders/content/folder-uuid-1") -> {
                calls.listing.incrementAndGet()
                respond(listingBody, HttpStatusCode.OK, json)
            }
            url.contains("/buckets/test-bucket/files/") && url.endsWith("/info") -> {
                calls.bridgeInfo.incrementAndGet()
                val fileId = url.substringAfter("/buckets/test-bucket/files/").substringBefore("/info")
                val index = bridgeIndexByFileId[fileId]
                if (index == null) {
                    respond("""{"error":"File not found"}""", HttpStatusCode.NotFound, json)
                } else {
                    respond(
                        """{"bucket":"test-bucket","id":"$fileId","index":"$index","size":1040,""" +
                            """"shards":[{"index":0,"hash":"${"ab".repeat(20)}"}]}""",
                        HttpStatusCode.OK,
                        json,
                    )
                }
            }
            else -> error("unexpected URL: $url")
        }
    }

    private fun service(engine: MockEngine) =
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

    private suspend fun commit(api: InternxtApiService) =
        commitWithRetry(
            api = api,
            bucket = "test-bucket",
            folderUuid = "folder-uuid-1",
            plainName = plainName,
            ext = "bin",
            fileSize = 1024L,
            encryptedSize = 1040L,
            indexHex = ourIndex,
            hashHex = "aa".repeat(32),
            shardUuid = "shard-uuid-1",
            startedAt = startedAt,
            clock = { startedAt.plusMillis(500) },
        )

    private inline fun withFinishUploadLog(block: (ListAppender<ILoggingEvent>) -> Unit) {
        val logger = LoggerFactory.getLogger("org.krost.unidrive.internxt.FinishUploadIdempotency") as ch.qos.logback.classic.Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            block(appender)
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
    }

    private fun ListAppender<ILoggingEvent>.warnLines(marker: String) = list.filter { it.level == Level.WARN }.map { it.formattedMessage }.filter { marker in it }

    private fun ListAppender<ILoggingEvent>.debugLines(marker: String) = list.filter { it.level == Level.DEBUG }.map { it.formattedMessage }.filter { marker in it }

    /** The WARN of one site: the hash of the plain name is on it, the name and the message are not. */
    private fun assertWarnHashed(
        warned: List<String>,
        never: List<String> = emptyList(),
    ) {
        assertTrue(warned.isNotEmpty(), "the WARN fired: $warned")
        for (line in warned) {
            assertFalse(plainName in line, "the clear name is not in the WARN: $line")
            assertTrue(LogPath.of(plainName) in line, "the WARN names the name's hash: $line")
            for (hidden in never) assertFalse(hidden in line, "'$hidden' is not in the WARN: $line")
        }
    }

    /** The DEBUG twin of one site: the clear name (and the message) are on it. */
    private fun assertDebugClear(
        debugged: List<String>,
        andAlso: List<String> = emptyList(),
    ) {
        assertTrue(debugged.isNotEmpty(), "the DEBUG twin fired")
        for (line in debugged) {
            assertTrue(plainName in line, "the clear name is on the DEBUG line: $line")
            for (extra in andAlso) assertTrue(extra in line, "'$extra' is on the DEBUG line: $line")
        }
    }

    // ---- the lost response ------------------------------------------------------------------------------------------

    @Test
    fun `a lost finish response warns with the name hash and never the message`() =
        runTest {
            val api =
                service(engine(Calls(), Finish.LOST_RESPONSE, listingWith(), emptyMap()))
            withFinishUploadLog { appender ->
                assertFailsWith<java.io.IOException> { commit(api) }

                assertWarnHashed(appender.warnLines("response lost"), never = listOf("prematurely closed"))
            }
        }

    @Test
    fun `the lost response clear name and message are on the debug line`() =
        runTest {
            val api =
                service(engine(Calls(), Finish.LOST_RESPONSE, listingWith(), emptyMap()))
            withFinishUploadLog { appender ->
                assertFailsWith<java.io.IOException> { commit(api) }

                assertDebugClear(appender.debugLines("response lost"), andAlso = listOf("prematurely closed"))
            }
        }

    // ---- the lost response whose commit landed ------------------------------------------------------------------------

    @Test
    fun `a landed commit found after a lost response warns with the name hash`() =
        runTest {
            val api =
                service(
                    engine(Calls(), Finish.LOST_RESPONSE, listingWith("bridge-fileId-OURS" to startedAt.minusSeconds(90)), mapOf("bridge-fileId-OURS" to ourIndex)),
                )
            withFinishUploadLog { appender ->
                commit(api)

                assertWarnHashed(appender.warnLines("landed server-side despite the lost response"))
            }
        }

    @Test
    fun `the landed commit clear name is on the debug line`() =
        runTest {
            val api =
                service(
                    engine(Calls(), Finish.LOST_RESPONSE, listingWith("bridge-fileId-OURS" to startedAt.minusSeconds(90)), mapOf("bridge-fileId-OURS" to ourIndex)),
                )
            withFinishUploadLog { appender ->
                commit(api)

                assertDebugClear(appender.debugLines("landed server-side despite the lost response"))
            }
        }

    // ---- the lost response with several same-name candidates -----------------------------------------------------------

    @Test
    fun `a disambiguated reconcile after a lost response warns with the name hash`() =
        runTest {
            val api =
                service(
                    engine(
                        Calls(),
                        Finish.LOST_RESPONSE,
                        listingWith("bridge-fileId-OURS" to startedAt.minusSeconds(30), "bridge-fileId-OTHER" to startedAt.minusSeconds(90)),
                        mapOf("bridge-fileId-OURS" to ourIndex, "bridge-fileId-OTHER" to foreignIndex),
                    ),
                )
            withFinishUploadLog { appender ->
                commit(api)

                assertWarnHashed(appender.warnLines("lost-response reconcile matched multiple candidates"))
            }
        }

    @Test
    fun `the disambiguated lost-response clear name is on the debug line`() =
        runTest {
            val api =
                service(
                    engine(
                        Calls(),
                        Finish.LOST_RESPONSE,
                        listingWith("bridge-fileId-OURS" to startedAt.minusSeconds(30), "bridge-fileId-OTHER" to startedAt.minusSeconds(90)),
                        mapOf("bridge-fileId-OURS" to ourIndex, "bridge-fileId-OTHER" to foreignIndex),
                    ),
                )
            withFinishUploadLog { appender ->
                commit(api)

                assertDebugClear(appender.debugLines("lost-response reconcile matched multiple candidates"))
            }
        }

    // ---- the lost response with nothing of ours landed ------------------------------------------------------------------

    @Test
    fun `a lost response with no landed commit warns with the name hash`() =
        runTest {
            val api =
                service(
                    engine(Calls(), Finish.LOST_RESPONSE, listingWith("bridge-fileId-OLD" to startedAt.minusSeconds(90)), mapOf("bridge-fileId-OLD" to foreignIndex)),
                )
            withFinishUploadLog { appender ->
                assertFailsWith<java.io.IOException> { commit(api) }

                assertWarnHashed(appender.warnLines("no landed commit found after finishUpload lost"))
            }
        }

    @Test
    fun `the no-landed-commit clear name is on the debug line`() =
        runTest {
            val api =
                service(
                    engine(Calls(), Finish.LOST_RESPONSE, listingWith("bridge-fileId-OLD" to startedAt.minusSeconds(90)), mapOf("bridge-fileId-OLD" to foreignIndex)),
                )
            withFinishUploadLog { appender ->
                assertFailsWith<java.io.IOException> { commit(api) }

                assertDebugClear(appender.debugLines("no landed commit found after finishUpload lost"))
            }
        }

    // ---- the 409 with several same-name candidates ---------------------------------------------------------------------

    @Test
    fun `a disambiguated reconcile after the 409 warns with the name hash`() =
        runTest {
            val api =
                service(
                    engine(
                        Calls(),
                        Finish.MISSING_UPLOADS_409,
                        listingWith("bridge-fileId-OURS" to startedAt.minusSeconds(30), "bridge-fileId-OTHER" to startedAt.minusSeconds(90)),
                        mapOf("bridge-fileId-OURS" to ourIndex, "bridge-fileId-OTHER" to foreignIndex),
                    ),
                )
            withFinishUploadLog { appender ->
                commit(api)

                assertWarnHashed(appender.warnLines("reconcile matched multiple candidates"))
            }
        }

    @Test
    fun `the 409 disambiguated clear name is on the debug line`() =
        runTest {
            val api =
                service(
                    engine(
                        Calls(),
                        Finish.MISSING_UPLOADS_409,
                        listingWith("bridge-fileId-OURS" to startedAt.minusSeconds(30), "bridge-fileId-OTHER" to startedAt.minusSeconds(90)),
                        mapOf("bridge-fileId-OURS" to ourIndex, "bridge-fileId-OTHER" to foreignIndex),
                    ),
                )
            withFinishUploadLog { appender ->
                commit(api)

                assertDebugClear(appender.debugLines("reconcile matched multiple candidates"))
            }
        }

    // ---- the 409 with nothing of ours landed -----------------------------------------------------------------------------

    @Test
    fun `an unreconciled 409 refuses the session and warns with the name hash`() =
        runTest {
            val api =
                service(
                    engine(Calls(), Finish.MISSING_UPLOADS_409, listingWith("bridge-fileId-OLD" to startedAt.minusSeconds(90)), mapOf("bridge-fileId-OLD" to foreignIndex)),
                )
            withFinishUploadLog { appender ->
                assertFailsWith<PermanentUploadFailureException> { commit(api) }

                assertWarnHashed(appender.warnLines("could not reconcile after finishUpload-409"))
            }
        }

    @Test
    fun `the unreconciled 409 clear name is on the debug line`() =
        runTest {
            val api =
                service(
                    engine(Calls(), Finish.MISSING_UPLOADS_409, listingWith("bridge-fileId-OLD" to startedAt.minusSeconds(90)), mapOf("bridge-fileId-OLD" to foreignIndex)),
                )
            withFinishUploadLog { appender ->
                assertFailsWith<PermanentUploadFailureException> { commit(api) }

                assertDebugClear(appender.debugLines("could not reconcile after finishUpload-409"))
            }
        }

    // ---- the messages that stay as they are: ids and messages, no path (pinned so a later edit does not sneak one in) ----

    @Test
    fun `a failed reconcile listing keeps its id argument and message`() =
        runTest {
            val api =
                service(
                    engine(Calls(), Finish.LOST_RESPONSE, listingWith(), emptyMap(), listingFault = HttpStatusCode.InternalServerError),
                )
            withFinishUploadLog { appender ->
                assertFailsWith<java.io.IOException> { commit(api) }

                val warned = appender.warnLines("reconcile listing failed")
                assertTrue(warned.isNotEmpty(), "the listing-failed WARN fired: ${appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }}")
                assertTrue("folder-uuid-1" in warned.single(), "the folder uuid is an id and stays: ${warned.single()}")
            }
        }
}
