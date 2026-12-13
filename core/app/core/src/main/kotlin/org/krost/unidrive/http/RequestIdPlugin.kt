package org.krost.unidrive.http

import io.ktor.client.call.HttpClientCall
import io.ktor.client.content.ObservableContent
import io.ktor.client.content.ProgressListener
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpReceivePipeline
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.Headers
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentLength
import io.ktor.util.AttributeKey
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.Job
import kotlinx.io.Buffer
import kotlinx.io.Source
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

/**
 * Per-request correlation id, sent as `X-Unidrive-Request-Id` and logged as `req=<id>`.
 * Not in the MDC: Ktor's pipelines do not carry it across dispatcher suspensions.
 * Read it with [requestId].
 */
val RequestIdKey: AttributeKey<String> = AttributeKey("unidrive.requestId")

// Nanotime the request was created at (its `→` line), from which [QueuedMsKey] is measured.
private val CreatedNanosKey: AttributeKey<Long> = AttributeKey("unidrive.requestCreatedNanos")

// Milliseconds the request waited locally from creation to send; reaches the `←` line as `queued=<ms>`.
private val QueuedMsKey: AttributeKey<Long> = AttributeKey("unidrive.requestQueuedMs")

// The endpoint class of the attempt (see [EndpointClassifier]); the WARN `←` line of an error reply names it (#1387).
private val EndpointClassKey: AttributeKey<String> = AttributeKey("unidrive.requestEndpointClass")

// The reply of this attempt whose size was unknown on arrival; its `←` line is logged once the count is final,
// or at the attempt's end.
private val CountedKey: AttributeKey<CountedReply> = AttributeKey("unidrive.countedReply")

// The counted body of this request whose length the builder did not declare; the `←` line and the attempt
// metrics read the bytes that actually left through it.
private val CountedUpKey: AttributeKey<CountedUp> = AttributeKey("unidrive.countedUp")

/** The correlation id of this request; `null` before the plugin has run or when it is not installed. */
fun HttpRequestBuilder.requestId(): String? = attributes.getOrNull(RequestIdKey)

// The class ends the line, after the size segment, so a parser that reads up to `(Nms) queued=Nms up=.. dn=..` still
// matches. Only the WARN lines of error replies carry it; the DEBUG lines of every request stay as they were.
private fun endpointSegment(endpointClass: String?): String = endpointClass?.let { " endpoint=$it" } ?: ""

// Process-wide id sequence with a random start: a recreated client cannot reuse ids, and two processes
// writing one log almost surely do not overlap.
private val requestIdSequence = AtomicLong(UUID.randomUUID().mostSignificantBits and 0xFFFFFFFFL)

/**
 * Ktor client plugin: `install(RequestId)`, optionally with `metrics`, `provider` and `endpoints` to report each
 * attempt as a [RequestAttempt]. Without a sink on the tap nothing is recorded, but attempts are still classified
 * for the abandonment WARN and the in-flight registry.
 */
@Suppress("TooGenericExceptionCaught") // the failure is classified, recorded and rethrown unchanged
@OptIn(io.ktor.utils.io.InternalAPI::class) // the counted reply replaces the response body (see CountedReply)
val RequestId =
    createClientPlugin("UnidriveRequestId", ::RequestIdConfig) {
        val log = LoggerFactory.getLogger("org.krost.unidrive.http.RequestId")
        val metrics = pluginConfig.metrics
        val provider = pluginConfig.provider
        val endpoints = pluginConfig.endpoints
        val profile = pluginConfig.profile
        val serverRequestIdHeaders = pluginConfig.serverRequestIdHeaders
        val inFlight = pluginConfig.inFlight
        val retries = RetryTracker()

        // One Send is one attempt: it sees a failure with no response, and a response whose job completes when the
        // body is consumed. Redirects and provider-level retries are separate attempts.
        on(Send) { request ->
            val startedAtMs = System.currentTimeMillis()
            val startNanos = System.nanoTime()
            val queuedMs =
                request.attributes.getOrNull(CreatedNanosKey)?.let { nanosToMs(System.nanoTime() - it) } ?: 0L
            request.attributes.put(QueuedMsKey, queuedMs)
            val method = request.method.value
            val endpointClass = endpoints.classify(method, request.url.host, "/" + request.url.encodedPathSegments.joinToString("/"))
            request.attributes.put(EndpointClassKey, endpointClass)
            val retryKey = RetryTracker.keyOf(method + ' ' + request.url.buildString())
            val retryNo = retries.retryNo(retryKey, startNanos)
            val openRequest = inFlight?.started(endpointClass)
            // A body whose size the builder did not declare is wrapped so the bytes that actually leave are
            // counted (the request side of the CountedReply below). A request with no body at all and a
            // protocol upgrade gain none.
            val countedUp =
                (request.body as? OutgoingContent)
                    ?.takeIf {
                        it.contentLength == null &&
                            it !is OutgoingContent.NoContent &&
                            it !is OutgoingContent.ProtocolUpgrade
                    }
                    ?.let { counted ->
                        CountedUp(counted, request.executionContext).also {
                            request.body = it.outgoing
                            request.attributes.put(CountedUpKey, it)
                        }
                    }

            fun report(
                outcome: AttemptOutcome,
                headersMs: Long?,
                bytesUp: Long?,
                bytesDown: Long?,
                throttled: Boolean,
                failure: Throwable? = null,
            ) {
                val endNanos = System.nanoTime()
                openRequest?.close()
                // An abandoned request leaves no ← line; this WARN names kind, class and duration, never id or path.
                // A cancel that a sibling's failure caused (#1387) is the group's doing: the failure itself is the
                // signal, so the cancelled attempts go to DEBUG, one line each.
                if (outcome == AttemptOutcome.TIMEOUT || outcome == AttemptOutcome.CANCELLED) {
                    val profileSegment = profile?.let { " [$it]" } ?: ""
                    val bySibling = outcome == AttemptOutcome.CANCELLED && failure?.isCancelledBySiblingFailure() == true
                    if (bySibling) {
                        if (log.isDebugEnabled) {
                            log.debug(
                                "request abandoned ({}): {} {}{} after {} ms, cancelled by a failing sibling",
                                outcome.wire,
                                provider,
                                endpointClass,
                                profileSegment,
                                nanosToMs(endNanos - startNanos),
                            )
                        }
                    } else {
                        log.warn(
                            "request abandoned ({}): {} {}{} after {} ms",
                            outcome.wire,
                            provider,
                            endpointClass,
                            profileSegment,
                            nanosToMs(endNanos - startNanos),
                        )
                    }
                }
                val sink = metrics?.sink ?: return
                retries.ended(retryKey, outcome.retryable, endNanos)
                // The sink promises not to throw; a broken one must still never fail the request that was measured.
                runCatching {
                    sink.record(
                        RequestAttempt(
                            startedAtMs = startedAtMs,
                            provider = provider,
                            endpointClass = endpointClass,
                            method = method,
                            outcome = outcome,
                            headersMs = headersMs,
                            totalMs = nanosToMs(endNanos - startNanos),
                            bytesUp = bytesUp,
                            bytesDown = bytesDown,
                            retryNo = retryNo,
                            throttled = throttled,
                        ),
                    )
                }
            }

            val call =
                try {
                    proceed(request)
                } catch (e: Throwable) {
                    // No answer came; a counted upload still names the bytes that left (declared bodies stay null).
                    report(AttemptOutcome.ofFailure(e), headersMs = null, bytesUp = countedUp?.bytesWritten(), bytesDown = null, throttled = false, failure = e)
                    throw e
                }
            val headersMs = nanosToMs(System.nanoTime() - startNanos)
            val response = call.response
            val status = response.status.value
            val throttled = status == HttpStatusCode.TooManyRequests.value || response.headers.contains(HttpHeaders.RetryAfter)
            // The declared length, or — for a body without one — what actually left by the time the answer came.
            val bytesUp = call.request.content.contentLength ?: countedUp?.bytesWritten()
            val counted = call.request.attributes.getOrNull(CountedKey)
            fun finish(cause: Throwable?) {
                val outcome = if (cause == null) AttemptOutcome.ofStatus(status) else AttemptOutcome.ofFailure(cause)
                // Without Content-Length the size is what the client read (unknown on failure). A counted body that
                // never finished logs its ← line here, so every attempt pairs a → with a ←.
                val bytesDown = if (cause == null) response.contentLength() ?: counted?.bytesRead() else null
                if (cause == null) counted?.logCountSoFar() else counted?.logUnknown()
                report(outcome, headersMs, bytesUp, bytesDown, throttled, cause)
            }
            val job = response.coroutineContext[Job]
            if (job == null) finish(null) else job.invokeOnCompletion { finish(it) }
            call
        }

        onRequest { request, _ ->
            val id = "%08x".format(requestIdSequence.getAndIncrement() and 0xFFFFFFFFL)
            request.attributes.put(CreatedNanosKey, System.nanoTime())
            request.attributes.put(RequestIdKey, id)
            request.headers.append(org.krost.unidrive.FrozenNames.REQUEST_ID_HEADER, id)
            if (log.isDebugEnabled) {
                log.debug(
                    "→ req={} {} {}",
                    id,
                    request.method.value,
                    redact(request.url.buildString()),
                )
            }
        }

        onResponse { response ->
            val request = response.call.request
            val id = request.attributes.getOrNull(RequestIdKey)
            val status = response.status.value
            val warn = status >= HttpStatusCode.BadRequest.value
            if (!warn && !log.isDebugEnabled) return@onResponse
            val queuedMs = request.attributes.getOrNull(QueuedMsKey) ?: 0L
            // The total runs from request creation; `queued=<ms>` tells the local wait apart from engine time.
            val elapsed =
                response.responseTime.timestamp - response.requestTime.timestamp + queuedMs
            // The profile is in the message because worker threads have no MDC. The server's request id rides
            // along for provider support. The up/dn byte segment follows `(Nms)` so regexes ending at `\d+ms\)`
            // still match. A reply without Content-Length is logged by the counting channel once its size is known.
            val upBytes = request.content.contentLength ?: request.attributes.getOrNull(CountedUpKey)?.bytesWritten()
            val dnBytes = response.contentLength() ?: return@onResponse
            val sizeSegment = formatSizeSegment(upBytes, dnBytes)
            val profileSegment = profile?.let { " [$it]" } ?: ""
            val serverId = serverRequestIdHeaders.firstNotNullOfOrNull { response.headers[it] }
            val srvSegment = serverId?.let { " srv=$it" } ?: ""
            if (warn) {
                log.warn(
                    "← req={}{}{} {} {} ({}ms) queued={}ms{}{}",
                    id ?: "--------",
                    profileSegment,
                    srvSegment,
                    status,
                    response.status.description,
                    elapsed,
                    queuedMs,
                    sizeSegment,
                    endpointSegment(request.attributes.getOrNull(EndpointClassKey)),
                )
            } else {
                log.debug(
                    "← req={}{}{} {} ({}ms) queued={}ms{}",
                    id ?: "--------",
                    profileSegment,
                    srvSegment,
                    status,
                    elapsed,
                    queuedMs,
                    sizeSegment,
                )
            }
        }

        // A reply without a size in its headers gets a counting body so the `←` line names the bytes actually read;
        // the attempt metrics read the same counter.
        client.receivePipeline.intercept(HttpReceivePipeline.Before) { response ->
            if (response.contentLength() != null) return@intercept
            val request = response.call.request
            val status = response.status.value
            val warn = status >= HttpStatusCode.BadRequest.value
            val debug = log.isDebugEnabled
            val queuedMs = request.attributes.getOrNull(QueuedMsKey) ?: 0L
            val elapsedMs = response.responseTime.timestamp - response.requestTime.timestamp
            val upBytes = request.content.contentLength ?: request.attributes.getOrNull(CountedUpKey)?.bytesWritten()
            val id = request.attributes.getOrNull(RequestIdKey) ?: "--------"
            val counted =
                CountedReply(response.rawContent) { dn ->
                    if (warn || debug) {
                        val sizeSegment = formatCountedSizeSegment(upBytes, dn)
                        val profileSegment = profile?.let { " [$it]" } ?: ""
                        val serverId = serverRequestIdHeaders.firstNotNullOfOrNull { response.headers[it] }
                        val srvSegment = serverId?.let { " srv=$it" } ?: ""
                        if (warn) {
                            log.warn(
                                "← req={}{}{} {} {} ({}ms) queued={}ms{}{}",
                                id,
                                profileSegment,
                                srvSegment,
                                status,
                                response.status.description,
                                elapsedMs + queuedMs,
                                queuedMs,
                                sizeSegment,
                                endpointSegment(request.attributes.getOrNull(EndpointClassKey)),
                            )
                        } else {
                            log.debug(
                                "← req={}{}{} {} ({}ms) queued={}ms{}",
                                id,
                                profileSegment,
                                srvSegment,
                                status,
                                elapsedMs + queuedMs,
                                queuedMs,
                                sizeSegment,
                            )
                        }
                    }
                }
            request.attributes.put(CountedKey, counted)
            subject = CountedHttpResponse(response, counted.channel)
        }
    }

/** Settings of [RequestId]; every one is optional. */
class RequestIdConfig {
    /** Where attempts are reported once the tap has a sink; null for a client that reports nothing. */
    var metrics: RequestMetricsTap? = null

    /** Counts the attempts open now; null when nobody asks. Read while requests run, so not a late-bound tap. */
    var inFlight: RequestInFlight? = null

    /** The provider id written into every attempt. */
    var provider: String = "unknown"

    /** Names the endpoints of this client's API; the default hides every path ([EndpointClassifier.OPAQUE]). */
    var endpoints: EndpointClassifier = EndpointClassifier.OPAQUE

    /** Profile name printed into the response line as `[profile]`; null omits it. */
    var profile: String? = null

    /** Response headers that may carry the server's own request id; the first present one prints as `srv=<id>`. */
    var serverRequestIdHeaders: List<String> = emptyList()
}

/**
 * The ` up=N dn=M` segment of the close line: empty when both counts are zero or both unknown,
 * otherwise `?` stands for a single unknown count.
 */
internal fun formatSizeSegment(
    up: Long?,
    dn: Long?,
): String {
    if (up == null && dn == null) return ""
    if (up == 0L && dn == 0L) return ""
    val upStr = up?.toString() ?: "?"
    val dnStr = dn?.toString() ?: "?"
    return " up=$upStr dn=$dnStr"
}

// Query strings can carry bearer tokens and access hashes (e.g. SAS-style URLs).
internal fun redact(url: String): String {
    val q = url.indexOf('?')
    return if (q < 0) url else url.substring(0, q) + "?<redacted>"
}

// Unlike [formatSizeSegment] this never drops the segment: a transfer that died early shows `dn=?`.
internal fun formatCountedSizeSegment(
    up: Long?,
    dn: Long?,
): String = if (dn == null) " up=${up ?: "?"} dn=?" else formatSizeSegment(up, dn)

/**
 * A reply whose size the headers did not name. [channel] counts the bytes read; [onDone] fires once with the final
 * count, the count so far if the attempt ends first, or null if the transfer died.
 */
internal class CountedReply(
    private val delegate: ByteReadChannel,
    private val onDone: (Long?) -> Unit,
) {
    private val logged = AtomicBoolean(false)

    val channel = CountingByteReadChannel(delegate, ::check)

    fun bytesRead(): Long = channel.bytesRead()

    fun logUnknown() {
        if (logged.compareAndSet(false, true)) onDone(null)
    }

    fun logCountSoFar() {
        if (logged.compareAndSet(false, true)) onDone(channel.bytesRead())
    }

    private fun check() {
        when {
            delegate.closedCause != null -> logUnknown()
            delegate.isClosedForRead -> if (logged.compareAndSet(false, true)) onDone(channel.bytesRead())
        }
    }
}

/**
 * A [ByteReadChannel] that counts bytes as it pulls them into a staging [Source]; at end of body everything
 * pulled has been consumed, so the count is the body size. [onProgress] fires at each step of the consumer's
 * read loop, including the end-of-body check.
 */
@OptIn(io.ktor.utils.io.InternalAPI::class)
internal class CountingByteReadChannel(
    private val delegate: ByteReadChannel,
    private val onProgress: () -> Unit,
) : ByteReadChannel {
    private val pulled = AtomicLong()
    private val staged = Buffer()

    fun bytesRead(): Long = pulled.get()

    override val readBuffer: Source get() = staged

    override val closedCause: Throwable? get() = delegate.closedCause

    override val isClosedForRead: Boolean
        get() {
            val done = delegate.isClosedForRead && staged.exhausted()
            if (done) onProgress()
            return done
        }

    override suspend fun awaitContent(min: Int): Boolean {
        while (true) {
            val moved = delegate.readBuffer.transferTo(staged)
            if (moved > 0) pulled.addAndGet(moved)
            if (staged.size >= min) return true
            if (delegate.isClosedForRead) {
                onProgress()
                return staged.size >= min
            }
            delegate.awaitContent((min - staged.size).toInt())
        }
    }

    override fun cancel(cause: Throwable?) {
        delegate.cancel(cause)
        onProgress()
    }
}

/**
 * The request side of [CountedReply]: a body without a declared length is wrapped in Ktor's own observable
 * content (the same wrapper `onUpload` installs), and [bytesWritten] names the bytes the transport pulled —
 * final once the answer arrived, the count so far if it came while the body was still going.
 */
@OptIn(io.ktor.utils.io.InternalAPI::class) // ObservableContent is the engine's own upload-progress wrapper
private class CountedUp(
    delegate: OutgoingContent,
    callContext: CoroutineContext,
) : ProgressListener {
    private val written = AtomicLong()
    private val content = ObservableContent(delegate, callContext, this)

    /** The body installed on the request in place of the delegate's. */
    val outgoing: OutgoingContent get() = content

    /** The bytes the transport pulled so far; 0 until it started pulling. */
    fun bytesWritten(): Long = written.get()

    override suspend fun onProgress(
        bytesSentTotal: Long,
        contentLength: Long?,
    ) {
        written.set(bytesSentTotal)
    }
}

// The original response with its body replaced by the counting channel; times and context stay the delegate's.
@OptIn(io.ktor.utils.io.InternalAPI::class)
private class CountedHttpResponse(
    private val delegate: HttpResponse,
    private val content: ByteReadChannel,
) : HttpResponse() {
    override val call: HttpClientCall get() = delegate.call

    override val status: HttpStatusCode get() = delegate.status

    override val version: HttpProtocolVersion get() = delegate.version

    override val requestTime: GMTDate get() = delegate.requestTime

    override val responseTime: GMTDate get() = delegate.responseTime

    override val rawContent: ByteReadChannel get() = content

    override val headers: Headers get() = delegate.headers

    override val coroutineContext: CoroutineContext get() = delegate.coroutineContext
}
