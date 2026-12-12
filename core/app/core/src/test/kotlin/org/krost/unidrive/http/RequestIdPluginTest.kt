package org.krost.unidrive.http

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * UD-255 regression: every outbound HTTP request must carry an
 * `X-Unidrive-Request-Id` header unique per call.
 */
class RequestIdPluginTest {
    // UD-811 audit: invariant is "every request carries a non-blank,
    // unique `X-Unidrive-Request-Id`." The previous body additionally
    // asserted `id.length == 8`, which pinned the current id format —
    // if the format ever changes (e.g. to 12 chars or a full UUID),
    // the test breaks without the contract being violated. Length
    // dropped; non-blank + unique remain.
    @Test
    fun `every request carries a non-blank unique X-Unidrive-Request-Id header`() =
        runTest {
            val seenIds = mutableListOf<String>()
            val engine =
                MockEngine { request ->
                    seenIds += request.headers["X-Unidrive-Request-Id"].orEmpty()
                    respond(
                        content = "ok",
                        status = HttpStatusCode.OK,
                        headers = headersOf("Content-Type", "text/plain"),
                    )
                }
            val client =
                HttpClient(engine) {
                    install(RequestId)
                }

            client.get("https://example.invalid/a")
            client.get("https://example.invalid/b")
            client.get("https://example.invalid/c")

            assertEquals(3, seenIds.size)
            seenIds.forEachIndexed { i, id ->
                assertTrue(id.isNotBlank(), "request $i should carry X-Unidrive-Request-Id; saw '$id'")
            }
            // Three distinct ids.
            assertEquals(seenIds.toSet().size, seenIds.size, "each request should get a fresh id; saw $seenIds")
        }

    // UD-811 audit: renamed from `request attribute exposes the id for
    // caller introspection`. The previous body tried to capture
    // `this.requestId()` inside the `client.request { ... }` lambda,
    // but that lambda runs during HttpRequestBuilder construction —
    // BEFORE the `RequestId` plugin's `onRequest` populates the
    // attribute. So `capturedFromBuilder` was always null, the
    // `if (capturedFromBuilder != null) { assertEquals(...) }` guard
    // never ran, and the test silently degenerated to "engine saw a
    // non-blank header." Renamed to match what the test actually
    // verifies: that the plugin populates the header before the
    // request reaches the engine. The "exposes via attribute for
    // caller introspection" use-case is not reachable from outside
    // the plugin's own `onResponse` hook and so cannot be black-box
    // tested; covered indirectly by the log line that pulls the
    // attribute in `onResponse`.
    @Test
    fun `RequestId plugin populates X-Unidrive-Request-Id before the request reaches the engine`() =
        runTest {
            val engine =
                MockEngine {
                    respond("ok", HttpStatusCode.OK)
                }
            val client =
                HttpClient(engine) {
                    install(RequestId)
                }

            val response = client.request("https://example.invalid/probe")
            assertEquals("ok", response.bodyAsText())

            val fromEngineHeader = engine.requestHistory.first().headers["X-Unidrive-Request-Id"]
            assertNotNull(
                fromEngineHeader,
                "engine must see the X-Unidrive-Request-Id header populated by the plugin",
            )
            assertTrue(
                fromEngineHeader.isNotBlank(),
                "X-Unidrive-Request-Id must be non-blank; got '$fromEngineHeader'",
            )
        }

    @Test
    fun `UD-773 formatSizeSegment suppresses both-zero and both-null`() {
        assertEquals("", formatSizeSegment(null, null))
        assertEquals("", formatSizeSegment(0L, 0L))
    }

    @Test
    fun `UD-773 formatSizeSegment emits up and dn for non-zero values`() {
        assertEquals(" up=12345 dn=30", formatSizeSegment(12345L, 30L))
        assertEquals(" up=0 dn=4194304", formatSizeSegment(0L, 4194304L))
        assertEquals(" up=999 dn=0", formatSizeSegment(999L, 0L))
    }

    @Test
    fun `UD-773 formatSizeSegment uses question-mark for unknown side`() {
        // Streaming response with known upload size.
        assertEquals(" up=12345 dn=?", formatSizeSegment(12345L, null))
        // Streaming upload with known response size.
        assertEquals(" up=? dn=30", formatSizeSegment(null, 30L))
    }

    @Test
    fun `redact strips query string`() {
        assertEquals("https://a.example/path?<redacted>", redact("https://a.example/path?token=secret"))
        assertEquals("https://a.example/path", redact("https://a.example/path"))
        // The original (secret) URL must not survive redaction verbatim.
        assertNotEquals(
            "https://a.example/path?token=secret",
            redact("https://a.example/path?token=secret"),
        )
    }

    // archive#644: the response line carries the profile and the server's own request id in the message itself,
    // because the MDC does not reach every worker thread. A client that names neither logs the old format.
    private suspend fun capturedLines(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("org.krost.unidrive.http.RequestId") as Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        try {
            block()
            return appender.list.map { it.formattedMessage }
        } finally {
            logger.detachAppender(appender)
        }
    }

    private fun responding(headers: Pair<String, String>? = null) =
        MockEngine { request ->
            respond(
                content = "ok",
                status = HttpStatusCode.OK,
                headers =
                    if (headers == null) {
                        headersOf("Content-Type" to listOf("text/plain"))
                    } else {
                        headersOf(headers.first to listOf(headers.second), "Content-Type" to listOf("text/plain"))
                    },
            )
        }

    @Test
    fun `two clients with different profiles log their own name from a thread without MDC`() =
        runTest {
            assertNull(MDC.get("profile"), "precondition: the test thread carries no profile MDC")
            fun client(name: String) =
                HttpClient(responding()) {
                    install(RequestId) { profile = name }
                }
            val alpha = client("alpha")
            val beta = client("beta")
            val lines =
                capturedLines {
                    alpha.get("https://example.invalid/a")
                    beta.get("https://example.invalid/b")
                }
            assertTrue(lines.any { it.startsWith("← req=") && it.contains(" [alpha] 200 ") }, "alpha's own line: $lines")
            assertTrue(lines.any { it.startsWith("← req=") && it.contains(" [beta] 200 ") }, "beta's own line: $lines")
            assertTrue(lines.none { it.contains("[alpha]") && it.contains("[beta]") }, "no line mixes the names: $lines")
            alpha.close()
            beta.close()
        }

    @Test
    fun `a client without a profile logs the old format byte for byte`() =
        runTest {
            val client = HttpClient(responding()) { install(RequestId) }
            val lines =
                capturedLines {
                    client.get("https://example.invalid/a")
                }
            val close = lines.last { it.startsWith("←") }
            assertTrue(
                Regex("""^← req=[^ ]+ 200 \(\d+ms\) queued=\d+ms( up=\S+ dn=\S+)?$""").matches(close),
                "the old close line with only queued added: $close",
            )
            assertTrue(" [" !in close && " srv=" !in close, "no new segments: $close")
            client.close()
        }

    @Test
    fun `a response carrying the server request id logs srv, one without logs none`() =
        runTest {
            val withHeader =
                HttpClient(responding("x-request-id" to "srv-abc-123")) {
                    install(RequestId) {
                        profile = "alpha"
                        serverRequestIdHeaders = listOf("x-request-id")
                    }
                }
            val withoutHeader =
                HttpClient(responding()) {
                    install(RequestId) {
                        profile = "alpha"
                        serverRequestIdHeaders = listOf("x-request-id")
                    }
                }
            val withLines =
                capturedLines {
                    withHeader.get("https://example.invalid/a")
                }.last { it.startsWith("←") }
            val withoutLines =
                capturedLines {
                    withoutHeader.get("https://example.invalid/b")
                }.last { it.startsWith("←") }
            assertTrue(" srv=srv-abc-123 " in " $withLines", "the server id is on the line: $withLines")
            assertTrue(
                Regex("""^← req=[^ ]+ \[alpha\] srv=srv-abc-123 200 \(\d+ms\) queued=\d+ms( up=\S+ dn=\S+)?$""").matches(withLines),
                "full shape: $withLines",
            )
            assertTrue(" srv=" !in withoutLines, "no header, no segment: $withoutLines")
            withHeader.close()
            withoutHeader.close()
        }

    @Test
    fun `no query string reaches the new log segments`() =
        runTest {
            val client =
                HttpClient(responding()) {
                    install(RequestId) {
                        profile = "alpha"
                        serverRequestIdHeaders = listOf("x-request-id")
                    }
                }
            val lines =
                capturedLines {
                    client.get("https://example.invalid/a?token=SECRET-VALUE")
                }
            assertTrue(lines.none { "SECRET-VALUE" in it }, "the redaction rule covers every line: $lines")
            client.close()
        }

    // gkrost/unidrive-cli#74: a request that ends by its timeout or a cancel leaves no ← line, so the log cannot say
    // what became of it - the stalled-upload diagnosis had to count unanswered → lines by hand. One WARN names the
    // kind, the endpoint class and the duration, and nothing that identifies the call (no id, no path, no query).
    @Test
    fun `a request abandoned by its timeout logs one WARN with class and duration`() =
        runTest {
            val engine =
                MockEngine { _ ->
                    throw java.net.SocketTimeoutException("read timed out")
                }
            val client =
                HttpClient(engine) {
                    install(RequestId) { profile = "alpha" }
                }
            val lines =
                capturedLines {
                    runCatching { client.get("https://example.invalid/drive/files?token=SECRET-VALUE") }
                }
            client.close()
            val abandoned = lines.filter { it.startsWith("request abandoned") }
            assertEquals(1, abandoned.size, "exactly one abandonment line: $lines")
            assertTrue("timeout" in abandoned[0], "the kind is named: $lines")
            assertTrue("GET external" in abandoned[0], "the endpoint class is named: $lines")
            assertTrue("[alpha]" in abandoned[0], "the profile travels in the message: $lines")
            assertTrue(Regex("""after \d+ ms""").containsMatchIn(abandoned[0]), "the duration is named: $lines")
            assertTrue("SECRET-VALUE" !in abandoned[0] && "req=" !in abandoned[0], "no id, no path, no query: $lines")
        }

    @Test
    fun `a request abandoned by a cancel logs one WARN`() =
        runTest {
            val engine =
                MockEngine { _ ->
                    awaitCancellation()
                }
            val client =
                HttpClient(engine) {
                    install(RequestId) { profile = "alpha" }
                }
            val lines =
                capturedLines {
                    coroutineScope {
                        val call = launch { client.get("https://example.invalid/a") }
                        runCurrent() // the request is on its way (the engine waits) when the caller gives up
                        call.cancel()
                        call.join()
                    }
                }
            client.close()
            val abandoned = lines.filter { it.startsWith("request abandoned") }
            assertEquals(1, abandoned.size, "exactly one abandonment line: $lines")
            assertTrue("cancelled" in abandoned[0], "the kind is named: $lines")
        }

    // gkrost/unidrive-cli#1387: a parallel group whose one request fails cancels its siblings; each of them was one
    // WARN (1,126 lines behind 64 HTTP 400s in a day), which buried the failure that started it. The cancel a
    // sibling's failure caused is the group's doing, not an abandoned request: DEBUG, still one line per attempt.
    @Test
    fun `requests cancelled because a sibling failed log at DEBUG and not at WARN`() =
        runTest {
            val engine = MockEngine { _ -> awaitCancellation() }
            val client = HttpClient(engine) { install(RequestId) { profile = "alpha" } }
            val logger = LoggerFactory.getLogger("org.krost.unidrive.http.RequestId") as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            val before = logger.level
            logger.level = Level.DEBUG
            logger.addAppender(appender)
            try {
                runCatching {
                    coroutineScope {
                        repeat(3) { launch { client.get("https://example.invalid/a") } }
                        runCurrent() // all three are on their way when the sibling fails
                        launch { throw IllegalStateException("the sibling's own failure") }
                    }
                }
            } finally {
                logger.detachAppender(appender)
                logger.level = before
                client.close()
            }
            val abandoned = appender.list.filter { it.formattedMessage.startsWith("request abandoned") }
            assertEquals(3, abandoned.size, "one line per cancelled attempt: ${appender.list.map { it.formattedMessage }}")
            assertTrue(abandoned.all { it.level == Level.DEBUG }, "none of them at WARN: ${abandoned.map { it.level }}")
            assertTrue(abandoned.all { "cancelled" in it.formattedMessage }, "the kind stays named")
        }

    @Test
    fun `a request cancelled by its caller with no failing sibling still logs at WARN`() =
        runTest {
            val engine = MockEngine { _ -> awaitCancellation() }
            val client = HttpClient(engine) { install(RequestId) { profile = "alpha" } }
            val logger = LoggerFactory.getLogger("org.krost.unidrive.http.RequestId") as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                coroutineScope {
                    val call = launch { client.get("https://example.invalid/a") }
                    runCurrent()
                    call.cancel()
                    call.join()
                }
            } finally {
                logger.detachAppender(appender)
                client.close()
            }
            val abandoned = appender.list.filter { it.formattedMessage.startsWith("request abandoned") }
            assertEquals(listOf(Level.WARN), abandoned.map { it.level })
        }

    // #1387: the failure that brought the group down is the one line left at WARN; quieting its cancelled siblings
    // must not quiet it.
    @Test
    fun `the failing sibling's own 400 stays the one WARN of its group`() =
        runTest {
            val engine =
                MockEngine { request ->
                    if (request.url.encodedPath == "/fail") respond("bad", HttpStatusCode.BadRequest) else awaitCancellation()
                }
            val client = HttpClient(engine) { install(RequestId) { profile = "alpha" } }
            val events =
                capturedEvents {
                    runCatching {
                        coroutineScope {
                            repeat(3) { launch { client.get("https://example.invalid/meta") } }
                            runCurrent()
                            launch {
                                val reply = client.get("https://example.invalid/fail")
                                error("HTTP ${reply.status.value}")
                            }
                        }
                    }
                }
            client.close()
            val warns = events.filter { it.level == Level.WARN }.map { it.formattedMessage }
            assertEquals(1, warns.size, "only the 400 warns: $warns")
            assertTrue(warns[0].startsWith("← req=") && " 400 " in warns[0], "the WARN is the failing reply: $warns")
            assertEquals(3, events.count { it.formattedMessage.startsWith("request abandoned") && it.level == Level.DEBUG })
        }

    // #1387 part 3: a 400 names the endpoint class it came from, so one 400 can be told from the next: the allow-listed
    // class (method and templated path, never an id), after the size segment so existing parsers of the line still match.
    private val driveEndpoints = EndpointClassifier(setOf("example.invalid"), setOf("drive", "files", "meta"))

    @Test
    fun `the WARN line of a 4xx reply names the endpoint class of the request`() =
        runTest {
            val engine = MockEngine { respond("bad", HttpStatusCode.BadRequest) }
            val client = HttpClient(engine) { install(RequestId) { endpoints = driveEndpoints } }
            val events = capturedEvents { client.get("https://example.invalid/drive/files/6f1c0a52-aaaa-bbbb-cccc-0123456789ab/meta") }
            client.close()
            val warn = events.single { it.level == Level.WARN }.formattedMessage
            assertTrue(warn.startsWith("← req=") && " 400 " in warn, warn)
            assertTrue(warn.endsWith(" endpoint=GET /drive/files/{id}/meta"), "the class ends the line: $warn")
            assertFalse("6f1c0a52" in warn, "never the id: $warn")
        }

    @Test
    fun `the WARN line of a 4xx reply without Content-Length names the endpoint class too`() =
        runTest {
            val engine =
                MockEngine { respond(ByteReadChannel("bad"), HttpStatusCode.BadRequest, headersOf("Content-Type", "application/json")) }
            val client = HttpClient(engine) { install(RequestId) { endpoints = driveEndpoints } }
            val events = capturedEvents { client.get("https://example.invalid/drive/files/abc/meta").bodyAsText() }
            client.close()
            val warn = events.single { it.level == Level.WARN }.formattedMessage
            assertTrue(" 400 " in warn && "dn=3" in warn, warn)
            assertTrue(warn.endsWith(" endpoint=GET /drive/files/{id}/meta"), "the class ends the line: $warn")
        }

    @Test
    fun `a success line is unchanged, and an unclassified client names the opaque class`() =
        runTest {
            val engine = MockEngine { request -> if (request.url.encodedPath == "/ok") respond("fine") else respond("bad", HttpStatusCode.BadRequest) }
            val client = HttpClient(engine) { install(RequestId) }
            val events =
                capturedEvents {
                    client.get("https://example.invalid/ok")
                    client.get("https://example.invalid/bad")
                }
            client.close()
            val lines = events.map { it.formattedMessage }.filter { it.startsWith("←") }
            assertEquals(2, lines.size, "$lines")
            assertTrue("endpoint=" !in lines.first { " 200 " in it }, "a success line is unchanged: $lines")
            assertTrue(lines.first { " 400 " in it }.endsWith(" endpoint=GET external"), "the default hides every path: $lines")
        }

    // #1387: a sibling that dies of a timeout cancels the others as a 400 does. The timed-out attempt is the one
    // timeout WARN; the attempts it cancelled did not time out and are DEBUG lines of kind "cancelled".
    @Test
    fun `requests cancelled because a sibling timed out log at DEBUG as cancelled, not as timeouts`() =
        runTest {
            val engine =
                MockEngine { request ->
                    if (request.url.encodedPath == "/slow") throw java.net.SocketTimeoutException("read timed out")
                    awaitCancellation()
                }
            val client = HttpClient(engine) { install(RequestId) { profile = "alpha" } }
            val events =
                capturedEvents {
                    runCatching {
                        coroutineScope {
                            repeat(3) { launch { client.get("https://example.invalid/meta") } }
                            runCurrent()
                            launch { client.get("https://example.invalid/slow") }
                        }
                    }
                }
            client.close()
            val abandoned = events.filter { it.formattedMessage.startsWith("request abandoned") }
            val warned = abandoned.filter { it.level == Level.WARN }.map { it.formattedMessage }
            assertEquals(1, warned.size, "only the attempt that timed out warns: $warned")
            assertTrue("(timeout)" in warned[0], "it is named a timeout: $warned")
            val quiet = abandoned.filter { it.level == Level.DEBUG }.map { it.formattedMessage }
            assertEquals(3, quiet.size, "one DEBUG line per cancelled sibling: $quiet")
            assertTrue(quiet.all { "(cancelled)" in it }, "a cancelled sibling is not a timeout: $quiet")
        }

    // #1387: a sibling's failure can cancel an attempt after its headers came, while the caller reads the body.
    @Test
    fun `a request cancelled by a failing sibling while its body streams logs at DEBUG`() =
        runTest {
            val engine =
                MockEngine { _ ->
                    respond(ByteChannel(autoFlush = true), HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "100"))
                }
            val client = HttpClient(engine) { install(RequestId) { profile = "alpha" } }
            val streaming = List(2) { CompletableDeferred<Unit>() }
            val events =
                capturedEvents {
                    runCatching {
                        coroutineScope {
                            streaming.forEach { started ->
                                launch {
                                    client.prepareGet("https://example.invalid/blob").execute { reply ->
                                        started.complete(Unit)
                                        reply.bodyAsText()
                                    }
                                }
                            }
                            streaming.forEach { it.await() }
                            launch { error("the sibling's own failure") }
                        }
                    }
                }
            client.close()
            val abandoned = events.filter { it.formattedMessage.startsWith("request abandoned") }
            assertEquals(listOf(Level.DEBUG, Level.DEBUG), abandoned.map { it.level }, "${abandoned.map { it.formattedMessage }}")
        }

    // A shutdown cancels the running pass with a reason of its own (SyncShutdown's STOP_REASON) and no failure:
    // every request it cuts is abandoned and warns, as before #1387.
    @Test
    fun `requests cut by a shutdown still log at WARN`() =
        runTest {
            val engine = MockEngine { _ -> awaitCancellation() }
            val client = HttpClient(engine) { install(RequestId) { profile = "alpha" } }
            val events =
                capturedEvents {
                    val run = launch { coroutineScope { repeat(2) { launch { client.get("https://example.invalid/a") } } } }
                    runCurrent()
                    run.cancel(kotlinx.coroutines.CancellationException("Stopped by signal"))
                    run.join()
                }
            client.close()
            val abandoned = events.filter { it.formattedMessage.startsWith("request abandoned") }
            assertEquals(listOf(Level.WARN, Level.WARN), abandoned.map { it.level })
        }

    @Test
    fun `a request cut by the caller's withTimeout still logs a timeout WARN`() =
        runTest {
            val engine = MockEngine { _ -> awaitCancellation() }
            val client = HttpClient(engine) { install(RequestId) { profile = "alpha" } }
            val events =
                capturedEvents {
                    runCatching { withTimeout(1_000) { client.get("https://example.invalid/a") } }
                }
            client.close()
            val abandoned = events.filter { it.formattedMessage.startsWith("request abandoned") }
            assertEquals(listOf(Level.WARN), abandoned.map { it.level })
            assertTrue("(timeout)" in abandoned[0].formattedMessage, abandoned[0].formattedMessage)
        }

    // Ktor's request timeout cancels the call with a CancellationException whose cause is its own timeout exception.
    @Test
    fun `a request cut by Ktor's request timeout still logs a timeout WARN`() =
        runTest {
            val engine = MockEngine { _ -> awaitCancellation() }
            val client =
                HttpClient(engine) {
                    install(io.ktor.client.plugins.HttpTimeout) { requestTimeoutMillis = 50 }
                    install(RequestId) { profile = "alpha" }
                }
            val events = capturedEvents { runCatching { client.get("https://example.invalid/a") } }
            client.close()
            val abandoned = events.filter { it.formattedMessage.startsWith("request abandoned") }
            assertEquals(listOf(Level.WARN), abandoned.map { it.level }, "${abandoned.map { it.formattedMessage }}")
            assertTrue("(timeout)" in abandoned[0].formattedMessage, abandoned[0].formattedMessage)
        }

    // The upload watchdog cancels the request it cuts with a CancellationException whose cause is its verdict, an
    // IOException: a cancel with a failure behind it, but the engine giving up on a request, not a sibling's doing.
    @Test
    fun `a request cut by the upload watchdog still logs at WARN`() =
        runTest {
            val engine = MockEngine { _ -> awaitCancellation() }
            val client = HttpClient(engine) { install(RequestId) { profile = "alpha" } }
            val events =
                capturedEvents {
                    val cut =
                        runCatching {
                            withUploadWatchdog(UploadProgress(1024), idleWindowMs = 50, responseWaitMs = 50, tickMs = 10) {
                                client.put("https://example.invalid/upload")
                            }
                        }.exceptionOrNull()
                    assertTrue(cut is UploadWatchdogException, "the watchdog cut it: $cut")
                }
            client.close()
            val abandoned = events.filter { it.formattedMessage.startsWith("request abandoned") }
            assertEquals(listOf(Level.WARN), abandoned.map { it.level }, "${abandoned.map { it.formattedMessage }}")
        }

    // Every event of the RequestId logger, DEBUG included, while [block] runs.
    private suspend fun capturedEvents(block: suspend () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger("org.krost.unidrive.http.RequestId") as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val before = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            logger.level = before
        }
        return appender.list.toList()
    }

    // gkrost/unidrive-cli#74: the attempts open now are counted while they run, so daemon.status's `requests`
    // object can say what the client is waiting for. The entry closes however the attempt ends.
    @Test
    fun `a request in flight shows in the registry and leaves it when it ends`() =
        runBlocking {
            val inFlight = RequestInFlight()
            val entered = Channel<Unit>(1)
            val release = Channel<Unit>(1)
            val engine =
                MockEngine { _ ->
                    entered.send(Unit)
                    release.receive()
                    respond("ok", HttpStatusCode.OK)
                }
            val client =
                HttpClient(engine) {
                    install(RequestId) { this.inFlight = inFlight }
                }
            val job = launch { client.get("https://example.invalid/a") }
            entered.receive()
            val open = inFlight.snapshot()
            assertEquals(listOf("GET external"), open.map { it.endpointClass }, "the one open attempt: $open")
            assertEquals(1, open.single().count)
            release.send(Unit)
            job.join()
            assertEquals(emptyList(), inFlight.snapshot(), "nothing stays open after the answer")
            client.close()
        }

    @Test
    fun `a request that never gets an answer stays in flight until it fails`() =
        runBlocking {
            val inFlight = RequestInFlight()
            val entered = Channel<Unit>(1)
            val release = Channel<Unit>(1)
            val engine =
                MockEngine { _ ->
                    entered.send(Unit)
                    release.receive()
                    throw java.net.SocketTimeoutException("read timed out")
                }
            val client =
                HttpClient(engine) {
                    install(RequestId) { this.inFlight = inFlight }
                }
            val job = launch { runCatching { client.get("https://example.invalid/a") } }
            entered.receive()
            assertTrue(inFlight.snapshot().isNotEmpty(), "the attempt without its answer is open")
            release.send(Unit)
            job.join()
            assertEquals(emptyList(), inFlight.snapshot(), "the failed attempt is closed")
            client.close()
        }

    // gkrost/unidrive-cli#460: every attempt counts once in its class's total, the ones that ended included, so
    // daemon.status's `requests.total` says how many calls a client made, not only which are open.
    @Test
    fun `every attempt counts once in its class's total and stays counted after it ends`() =
        runBlocking {
            val inFlight = RequestInFlight()
            val engine = MockEngine { _ -> respond("ok", HttpStatusCode.OK) }
            val client =
                HttpClient(engine) {
                    install(RequestId) { this.inFlight = inFlight }
                }
            assertEquals(emptyMap(), inFlight.totals(), "nothing counted before the first call")
            repeat(3) { client.get("https://example.invalid/a") }
            assertEquals(mapOf("GET external" to 3L), inFlight.totals(), "three calls, three attempts")
            assertEquals(emptyList(), inFlight.snapshot(), "and none of them is open")
            client.close()
        }

    // The KDoc's rule, pinned on the totals side: a redirect (like a provider-level retry) is a further request
    // through the plugin's send hook, so it counts again — one logical call, two attempts.
    @Test
    fun `a redirect counts as a second attempt in its class's total`() =
        runBlocking {
            val inFlight = RequestInFlight()
            val sends = java.util.concurrent.atomic.AtomicInteger()
            val engine =
                MockEngine { _ ->
                    if (sends.incrementAndGet() == 1) {
                        respond("", HttpStatusCode.Found, headers = headersOf(HttpHeaders.Location, "https://example.invalid/b"))
                    } else {
                        respond("ok", HttpStatusCode.OK)
                    }
                }
            val client =
                HttpClient(engine) {
                    install(RequestId) { this.inFlight = inFlight }
                    followRedirects = true
                }
            client.get("https://example.invalid/a")
            assertEquals(mapOf("GET external" to 2L), inFlight.totals(), "the redirect is its own attempt")
            assertEquals(emptyList(), inFlight.snapshot(), "and neither of the two stays open")
            client.close()
        }

    // gkrost/unidrive-cli#416: a reply whose Content-Length is absent logs the size the client read,
    // not ?, so metadata GETs stop falling out of the byte accounting. The line is logged when the
    // body has been read, which is when the size becomes known.
    @Test
    fun `a JSON reply logs its counted size instead of a question mark`() =
        runTest {
            val body = """{"name":"unidrive","items":[1,2,3]}"""
            val engine =
                MockEngine { _ ->
                    respond(
                        content = ByteReadChannel(body),
                        status = HttpStatusCode.OK,
                        headers = headersOf("Content-Type", "application/json"),
                    )
                }
            val client = HttpClient(engine) { install(RequestId) }
            val lines =
                capturedLines {
                    assertEquals(body.length, client.get("https://example.invalid/drive/items/abc").bodyAsText().length)
                }
            val close = lines.last { it.startsWith("←") }
            assertTrue("dn=${body.length}" in close, "the read body size is on the line: $close")
            assertTrue("dn=?" !in close, "a known size does not log ?: $close")
            client.close()
        }

    // gkrost/unidrive-cli#416: the local wait from the request's creation to its send is its own number
    // next to the total, so a rise in the total can be split into local queueing and server time.
    private val sendDelayPlugin =
        createClientPlugin("send-delay") {
            on(Send) { request ->
                delay(150)
                proceed(request)
            }
        }

    @Test
    fun `a request delayed before its send logs queued at or above the delay and at most the total`() =
        runBlocking {
            val client =
                HttpClient(responding()) {
                    install(sendDelayPlugin)
                    install(RequestId)
                }
            val lines = capturedLines { client.get("https://example.invalid/a") }
            val close = lines.last { it.startsWith("←") }
            val queued = Regex(""" queued=(\d+)ms""").find(close)?.groupValues?.get(1)?.toLong()
            assertNotNull(queued, "queued is on the line: $close")
            assertTrue(queued >= 150, "queued covers the delay before the send: $close")
            val total = Regex("""\((\d+)ms\)""").find(close)?.groupValues?.get(1)?.toLong()
            assertNotNull(total, "the total is on the line: $close")
            assertTrue(queued <= total, "queued does not exceed the total: $close")
            client.close()
        }

    // gkrost/unidrive-cli#416: a body the client reads to the end reports its counted size, and a
    // body that dies mid-transfer reports unknown; the reply line renders unknown as dn=? (which the
    // plain suppression rules would otherwise drop when the request has no body either).
    @Test
    @OptIn(io.ktor.utils.io.InternalAPI::class)
    fun `a counted reply reports its count when the body is read and unknown when it dies`() =
        runTest {
            suspend fun countedBody(content: String, complete: Boolean): Triple<CountedReply, ByteChannel, Channel<Long?>> {
                val wire = ByteChannel(autoFlush = true)
                wire.writeBuffer.write(content.encodeToByteArray(), 0, content.length)
                if (complete) wire.flushAndClose() // the whole body arrives and the transfer ends
                else wire.flush() // some bytes arrived, the body stays open
                val ended = Channel<Long?>(1)
                val counted =
                    CountedReply(wire) { dn -> ended.trySend(dn) }
                return Triple(counted, wire, ended)
            }

            val (readable, readableWire, readableEnd) = countedBody("abc", complete = true)
            assertEquals(3, readable.channel.readAvailable(ByteArray(3), 0, 3))
            // The read loops of a body consumer end by this check, which is where the reply learns
            // that its size is final.
            assertTrue(readable.channel.isClosedForRead, "nothing is left after the whole body")
            withTimeout(1000L) {
                assertEquals(3L, readableEnd.receive(), "the count when the body is read to the end")
            }
            readableWire.cancel(null)

            val (dying, dyingWire, dyingEnd) = countedBody("abc", complete = false)
            assertEquals(2, dying.channel.readAvailable(ByteArray(2), 0, 2))
            // The client cancels the channel it holds, which is the counting one, as it would in a
            // request whose body dies mid-transfer.
            dying.channel.cancel(java.io.IOException("reset mid-body"))
            withTimeout(1000L) { assertNull(dyingEnd.receive(), "no size when the body dies mid-transfer") }
            dyingWire.cancel(null)
        }

    // gkrost/unidrive-cli#416: a successful attempt whose body the caller never reads (a delete's 204
    // among the callers) still pairs its → with exactly one ←, and the line names the body's size,
    // not ?. On today's Ktor this is the body saving's doing (it reads the body to its end behind the
    // caller's back), so this test does not reach the attempt-end fallback: the streamed test below does.
    @Test
    fun `a reply without Content-Length whose body is never read still logs its line through the body saving`() =
        runTest {
            val engine =
                MockEngine { _ ->
                    respond(
                        content = ByteReadChannel("gone"),
                        status = HttpStatusCode.NoContent,
                        headers = headersOf("Content-Type", "application/json"),
                    )
                }
            val client = HttpClient(engine) { install(RequestId) }
            val lines =
                capturedLines {
                    client.request("https://example.invalid/drive/items/abc") {
                        method = HttpMethod.Delete
                    }
                    runCurrent() // the attempt ends with its body unread when the request completes
                }
            assertTrue(lines.any { it.startsWith("→") }, "the request line is there: $lines")
            assertEquals(1, lines.count { it.startsWith("←") }, "one reply line for one request: $lines")
            val close = lines.last { it.startsWith("←") }
            assertTrue("204" in close, "the status is on the line: $close")
            assertTrue("dn=4" in close, "the body's size is on the line, not ?: $close")
            client.close()
        }

    // gkrost/unidrive-cli#416: CountedReply on its own: logCountSoFar names the count so far, and a later
    // end or failure of the same reply logs nothing again. That the attempt's end calls it is pinned by
    // the streamed test below.
    @Test
    @OptIn(io.ktor.utils.io.InternalAPI::class)
    fun `CountedReply logCountSoFar logs the count so far exactly once`() =
        runTest {
            val wire = ByteChannel(autoFlush = true)
            wire.writeBuffer.write("abc".encodeToByteArray(), 0, 3)
            wire.flush() // bytes arrived, the body stays open — nobody reads it
            val ended = Channel<Long?>(1)
            val counted = CountedReply(wire) { dn -> ended.trySend(dn) }

            counted.logCountSoFar()
            withTimeout(1000L) { assertEquals(0L, ended.receive(), "the count so far when the attempt ends first") }

            // The body's own end and a later failure are both late: one reply, one line.
            assertEquals(3, counted.channel.readAvailable(ByteArray(3), 0, 3))
            counted.logUnknown()
            assertNull(ended.tryReceive().getOrNull(), "no second line for the same reply")
            wire.cancel(null)
        }

    // The counting channel answers a wait for `atLeast` bytes with the bytes still missing, not with
    // the whole count again: with bytes already staged and the wire pausing before the rest, waiting
    // for the full count on the wire stalls even once enough of the remainder has arrived.
    @Test
    @OptIn(io.ktor.utils.io.InternalAPI::class)
    fun `awaitContent is satisfied once the remainder of the asked bytes has arrived`() =
        runTest {
            val wire = ByteChannel(autoFlush = true)
            wire.writeBuffer.write("abc".encodeToByteArray(), 0, 3)
            wire.flush() // some bytes arrived, the body stays open — only two more ever come
            val counted = CountingByteReadChannel(wire) { }

            val satisfied = CompletableDeferred<Boolean>()
            val waiter =
                launch {
                    satisfied.complete(counted.awaitContent(5))
                }
            runCurrent() // the waiter parks on the wire with the three staged bytes
            wire.writeBuffer.write("de".encodeToByteArray(), 0, 2)
            wire.flush()

            val done = withTimeoutOrNull(1000L) { satisfied.await() }
            assertTrue(done == true, "the wait ends once the remainder arrives on the wire")
            waiter.cancel()
            wire.cancel(null)
        }

    // gkrost/unidrive-cli#416 (review of #428): the attempt's own successful end is what logs the reply line of a
    // body nobody read to its end. With today's Ktor the body saving drains a plain call's body first, so the
    // case is driven here directly: a streamed reply whose body is still open, and the response's own job
    // completed successfully — what `finish(null)` is attached to. Without that call there is no ← line at
    // all until the body ends; with it there is exactly one, with the count so far.
    @Test
    @OptIn(io.ktor.utils.io.InternalAPI::class)
    fun `an attempt that ends successfully with its body still open logs its line with the count so far`() =
        runBlocking {
            val wire = ByteChannel(autoFlush = true)
            wire.writeBuffer.write("abc".encodeToByteArray(), 0, 3)
            wire.flush() // bytes arrived, the body stays open, nothing reads it
            val engine =
                MockEngine { _ ->
                    respond(content = wire, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
                }
            val client = HttpClient(engine) { install(RequestId) }
            // Without the attempt-end call nothing is logged while the body stays open (the only line would
            // come later, from the body's cancel, as dn=?); with it the line is there at the attempt's end.
            var atAttemptEnd: List<String> = emptyList()
            val all =
                capturedLines {
                    client.prepareGet("https://example.invalid/drive/items/abc").execute { response ->
                        val job = response.coroutineContext[Job]
                        assertTrue(job is CompletableJob, "the response's job can be completed by the test: $job")
                        atAttemptEnd =
                            capturedLines {
                                assertTrue(job.complete(), "the attempt's job completes successfully")
                                job.join()
                            }
                    }
                }
            val atEnd = atAttemptEnd.filter { it.startsWith("←") }
            assertEquals(1, atEnd.size, "the attempt's end logs the reply line while the body is still open: $atAttemptEnd")
            assertTrue("200" in atEnd.single(), "the status is on the line: ${atEnd.single()}")
            assertTrue("dn=?" !in atEnd.single(), "the count so far, not unknown: ${atEnd.single()}")
            assertEquals(1, all.count { it.startsWith("←") }, "and no second line when the body ends later: $all")
            wire.cancel(null)
            client.close()
        }

    @Test
    fun `the counted segment renders dn as a question mark when the size is unknown`() {
        assertEquals(" up=? dn=?", formatCountedSizeSegment(null, null))
        assertEquals(" up=0 dn=?", formatCountedSizeSegment(0L, null))
        assertEquals(" up=? dn=7", formatCountedSizeSegment(null, 7L))
        assertEquals(" up=0 dn=35", formatCountedSizeSegment(0L, 35L))
    }

    // The review of #571: the → line keeps its shape at DEBUG (the id 8 hex characters, the query
    // redacted) while the id no longer comes from a per-request UUID.
    @Test
    fun `the request line keeps its shape and the id stays 8 hexadecimal characters`() =
        runTest {
            val seen = mutableListOf<String>()
            val engine =
                MockEngine { request ->
                    seen += request.headers["X-Unidrive-Request-Id"].orEmpty()
                    respond("ok", HttpStatusCode.OK, headers = headersOf("Content-Type", "text/plain"))
                }
            val client = HttpClient(engine) { install(RequestId) }
            val lines =
                capturedLines {
                    repeat(3) { client.get("https://example.invalid/a?token=SECRET") }
                }
            client.close()
            val opens = lines.filter { it.startsWith("→") }
            assertEquals(3, opens.size, "one → line per request: $lines")
            for (line in opens) {
                assertTrue(
                    Regex("""^→ req=[0-9a-f]{8} GET https://example\.invalid/a\?<redacted>$""").matches(line),
                    "the open line's shape: $line",
                )
            }
            assertEquals(seen.size, seen.toSet().size, "every request its own id")
        }

    // gkrost/unidrive-cli#1213: a body whose length the builder did not declare (a chunked storage PUT) is
    // wrapped with a counting body, so the ← line names the bytes that actually left instead of ?. The mock
    // drains the body first, as the OkHttp engine does when it writes it.
    @Test
    fun `a streamed upload logs the bytes that left instead of a question mark`() =
        runTest {
            val payload = "0123456789"
            val engine =
                MockEngine { request ->
                    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                    request.body.toByteArray() // the engine writes the body; the counter counts what it pulled
                    respond("ok", HttpStatusCode.OK, headers = headersOf("Content-Type", "text/plain"))
                }
            val client = HttpClient(engine) { install(RequestId) }
            val lines =
                capturedLines {
                    client.put("https://storage.example.invalid/shard") {
                        setBody(ByteReadChannel(payload.encodeToByteArray()))
                    }.bodyAsText()
                }
            client.close()
            val close = lines.last { it.startsWith("←") }
            assertTrue(" up=${payload.length} dn=" in close, "the counted upload is on the line: $close")
            assertTrue(" up=?" !in close && " up=0 " !in close, "no question mark and no zero for a body that left: $close")
        }

    // gkrost/unidrive-cli#1213: the attempt metrics read the same counter, so a streamed upload's bytesUp is
    // the volume that left, not null.
    @Test
    fun `the attempt metrics carry the counted upload for a body without a declared length`() =
        runBlocking {
            val payload = "0123456789"
            val attempts = java.util.concurrent.CopyOnWriteArrayList<RequestAttempt>()
            val tap = RequestMetricsTap().also { it.sink = RequestMetricsSink { attempts += it } }
            val engine =
                MockEngine { request ->
                    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                    request.body.toByteArray() // the engine writes the body; the counter counts what it pulled
                    respond("ok", HttpStatusCode.OK, headers = headersOf("Content-Type", "text/plain"))
                }
            val client = HttpClient(engine) { install(RequestId) { metrics = tap } }
            client.put("https://storage.example.invalid/shard") {
                setBody(ByteReadChannel(payload.encodeToByteArray()))
            }.bodyAsText()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (attempts.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
            client.close()
            assertEquals(1, attempts.size, "one attempt recorded: $attempts")
            assertEquals(payload.length.toLong(), attempts.single().bytesUp, "the counted upload: $attempts")
        }

    // gkrost/unidrive-cli#1213: the bytes that left are the volume even when no answer came — an attempt that
    // fails after the body was written records the counted upload, not null.
    @Test
    fun `an upload that left but got no answer keeps its counted volume in the metrics`() =
        runBlocking {
            val payload = "0123456789"
            val attempts = java.util.concurrent.CopyOnWriteArrayList<RequestAttempt>()
            val tap = RequestMetricsTap().also { it.sink = RequestMetricsSink { attempts += it } }
            val engine =
                MockEngine { request ->
                    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                    request.body.toByteArray() // the whole body left
                    throw java.io.IOException("the connection cut before an answer")
                }
            val client = HttpClient(engine) { install(RequestId) { metrics = tap } }
            runCatching {
                client.put("https://storage.example.invalid/shard") {
                    setBody(ByteReadChannel(payload.encodeToByteArray()))
                }.bodyAsText()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (attempts.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
            client.close()
            assertEquals(1, attempts.size, "one attempt recorded: $attempts")
            val attempt = attempts.single()
            assertEquals(payload.length.toLong(), attempt.bytesUp, "the counted upload survives the lost answer: $attempt")
            assertTrue(attempt.outcome != AttemptOutcome.OK, "no answer arrived: $attempt")
        }

    // gkrost/unidrive-cli#1213: a body with a declared length is left alone — the engine sees the content the
    // builder set, and the line keeps naming the declared length.
    @Test
    fun `a body with a declared length arrives at the engine unchanged and logs its declared up`() =
        runTest {
            val declared = object : io.ktor.http.content.OutgoingContent.WriteChannelContent() {
                override val contentLength: Long = 4096L
                override suspend fun writeTo(channel: io.ktor.utils.io.ByteWriteChannel) {
                    channel.writeFully("x".repeat(4096).encodeToByteArray())
                    channel.flushAndClose()
                }
            }
            var seen: Any? = null
            val engine =
                MockEngine { request ->
                    seen = request.body
                    respond("ok", HttpStatusCode.OK, headers = headersOf("Content-Type", "text/plain"))
                }
            val client = HttpClient(engine) { install(RequestId) }
            val lines =
                capturedLines {
                    client.put("https://storage.example.invalid/bucket/key") {
                        setBody(declared)
                    }.bodyAsText()
                }
            client.close()
            assertTrue(seen === declared, "the declared body reaches the engine as itself: $seen")
            val close = lines.last { it.startsWith("←") }
            assertTrue(" up=4096 dn=" in close, "the declared length is on the line: $close")
        }

    // gkrost/unidrive-cli#1213: a request without a body must not gain one — wrapping EmptyContent would turn
    // the GET into a chunked-body request.
    @Test
    fun `a request without a body arrives at the engine without one`() =
        runTest {
            var seen: Any? = null
            val engine =
                MockEngine { request ->
                    seen = request.body
                    respond("ok", HttpStatusCode.OK, headers = headersOf("Content-Type", "text/plain"))
                }
            val client = HttpClient(engine) { install(RequestId) }
            client.get("https://example.invalid/a")
            client.close()
            assertTrue(seen is io.ktor.http.content.OutgoingContent.NoContent, "no body was added: $seen")
        }

    // The review of #571: the counter ids stay unique well past the lengths the old UUID draw covered.
    @Test
    fun `ten thousand sequential requests keep distinct ids in the header format`() =
        runTest {
            val seen = mutableListOf<String>()
            val engine =
                MockEngine { request ->
                    seen += request.headers["X-Unidrive-Request-Id"].orEmpty()
                    respond("ok", HttpStatusCode.OK, headers = headersOf("Content-Type", "text/plain"))
                }
            val client = HttpClient(engine) { install(RequestId) }
            repeat(10_000) { client.get("https://example.invalid/a") }
            client.close()
            assertEquals(10_000, seen.size)
            assertTrue(seen.all { Regex("[0-9a-f]{8}").matches(it) }, "8 hex characters each")
            assertEquals(seen.size, seen.toSet().size, "no id repeats")
        }

    // The follow-up review of #571: the sequence is process-wide, so a client recreated mid-run cannot
    // restart the counter onto ids another client already used. With the per-client prefix scheme this
    // replaces, 257 first requests could draw at most 256 different ids (the prefix has 8 bits) and had
    // to collide; here every freshly built client draws its own id from the one shared sequence.
    @Test
    fun `two hundred fifty-seven clients one request each never repeat an id`() =
        runTest {
            val seen = mutableListOf<String>()
            val engine =
                MockEngine { request ->
                    seen += request.headers["X-Unidrive-Request-Id"].orEmpty()
                    respond("ok", HttpStatusCode.OK, headers = headersOf("Content-Type", "text/plain"))
                }
            repeat(257) {
                val client = HttpClient(engine) { install(RequestId) }
                client.get("https://example.invalid/a")
                client.close()
            }
            assertEquals(257, seen.size)
            assertTrue(seen.all { Regex("[0-9a-f]{8}").matches(it) }, "8 hex characters each")
            assertEquals(seen.size, seen.toSet().size, "no id repeats across clients")
        }

    // The review of #571: the →/← DEBUG lines are not built when DEBUG is off, the header stays, and a
    // 4xx reply still logs its WARN line.
    @Test
    fun `with DEBUG off no request or reply line is logged, the header stays, and a 4xx still warns`() =
        runTest {
            val logger = LoggerFactory.getLogger("org.krost.unidrive.http.RequestId") as Logger
            val previous = logger.level
            logger.level = Level.INFO
            try {
                val seen = mutableListOf<String>()
                val engine =
                    MockEngine { request ->
                        seen += request.headers["X-Unidrive-Request-Id"].orEmpty()
                        if (request.url.encodedPath == "/bad") {
                            respond("no", HttpStatusCode.BadRequest, headers = headersOf("Content-Type", "text/plain"))
                        } else {
                            respond("ok", HttpStatusCode.OK, headers = headersOf("Content-Type", "text/plain"))
                        }
                    }
                val client = HttpClient(engine) { install(RequestId) }
                val lines =
                    capturedLines {
                        client.get("https://example.invalid/a")
                        client.get("https://example.invalid/bad")
                    }
                client.close()
                assertEquals(2, seen.size, "the header is sent for every request: $seen")
                assertTrue(seen.all { it.isNotBlank() }, "and it carries an id: $seen")
                assertEquals(
                    1,
                    lines.count { it.startsWith("←") },
                    "the 400's WARN line is the only reply line: $lines",
                )
                assertTrue(lines.none { it.startsWith("→") }, "no request line at INFO: $lines")
                assertTrue(lines.last { it.startsWith("←") }.contains(" 400 "), "the warn names the status: $lines")
            } finally {
                logger.level = previous
            }
        }
}
