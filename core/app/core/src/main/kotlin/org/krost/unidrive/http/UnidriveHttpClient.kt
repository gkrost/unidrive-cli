package org.krost.unidrive.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Protocol
import java.io.EOFException
import java.io.IOException
import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * The one place that names the HTTP engine of the data plane: every Ktor client of the app is built here, so another
 * engine jar on the class path cannot change the engine of a client that named none.
 *
 * OkHttp, not CIO: CIO opens a dedicated connection (and a full TLS handshake, no resumption) for every request
 * that is not a plain GET/HEAD or that runs under `HttpTimeout`. OkHttp pools connections and maps `HttpTimeout`'s
 * connect and socket (read-idle) timeouts; the request timeout stays with the Ktor plugin. The JDK client has no
 * socket idle timeout, which would disable stall detection of downloads.
 *
 * Fixed here because the defaults would change behaviour:
 * - HTTP/1.1 only (OkHttp would negotiate h2 over TLS).
 * - One connection pool and one dispatcher for all calls: Ktor derives an OkHttp client per distinct timeout setting,
 *   each with its own dispatcher, and the default admits 5 calls per host where the retry budgets admit up to 16.
 * - Dispatcher threads are daemons, so an idle one cannot keep a one-shot CLI process alive.
 * - Idle connections are dropped after [IDLE_CONNECTION_SECONDS].
 * - TLS writes are gathered into whole records instead of one record per 8 KiB Okio segment
 *   ([CoalescingSslSocketFactory]; #1365).
 *
 * A pooled connection the server closed: OkHttp has no reader on an idle connection and learns of the close only on
 * use, as an EOF on zero bytes ("unexpected end of stream", `newline not found: limit=0`) or a reset. OkHttp's own
 * `retryOnConnectionFailure` cannot stay on because it also re-sends a body whose write was committed and whose answer
 * was lost. Instead, retry only where the request provably or harmlessly did not take effect:
 * - Before a non-GET/HEAD request goes out on an HTTP/1.1 connection idle for [PROBE_AFTER_IDLE_NANOS] or more, a
 *   network interceptor probes it with a 1 ms read. A closed connection is dropped with every other idle one (the
 *   server closes them together) and the request is sent on a fresh connection; nothing was written, so this is safe
 *   for a PUT with a body. 10 s is as long as OkHttp itself waits; at 50 ms the probe ran, and timed out, before
 *   nearly every request of a burst. Reads are not probed: the next bullet recovers them, and on Windows the 1 ms read
 *   waits for the next timer tick (2 to 16 ms, a blocked dispatcher thread per request). Idle time runs from
 *   `connectionReleased` (response body read), not from the response headers.
 * - A GET or HEAD that fails before its answer on a connection-level error (EOF, reset; not a timeout, refused
 *   connect or cancellation) is sent once more, never on the connection that failed. Idle connections are dropped
 *   first only when that connection had been idle for [PROBE_AFTER_IDLE_NANOS] or more; otherwise the retry may take
 *   one used a moment ago, and every TLS connection dropped costs a handshake when the next request opens one again.
 * - Nothing else is retried: a written body whose answer was lost surfaces to the providers' ladders.
 */
public fun unidriveHttpClient(
    tls: ClientTls? = null,
    staleProbeAfterIdleMs: Long? = null,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient =
    buildUnidriveHttpClient(
        tls,
        probeAfterIdleNanos = staleProbeAfterIdleMs?.times(1_000_000L) ?: PROBE_AFTER_IDLE_NANOS,
        configure = configure,
    )

/**
 * Test seams: the name lookup, a count of probes, the idle time before a probe (see [probeFindsItClosed]), the plain
 * sockets (OkHttp's default; a test counts their writes) and whether TLS writes are gathered (a measurement compares both).
 */
internal fun buildUnidriveHttpClient(
    tls: ClientTls? = null,
    lookup: Dns? = null,
    onProbe: (() -> Unit)? = null,
    probeAfterIdleNanos: Long = PROBE_AFTER_IDLE_NANOS,
    rawSockets: SocketFactory = SocketFactory.getDefault(),
    gatherTlsWrites: Boolean = true,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient {
    // Built once here, not per OkHttp client Ktor derives: the pool reuses a connection only for an equal factory.
    val tlsSockets =
        when {
            !gatherTlsWrites -> null
            tls != null -> CoalescingSslSocketFactory(tls.socketFactory, tls.trustManager)
            else -> CoalescingSslSocketFactory.platform
        }
    val pool = ConnectionPool(MAX_IDLE_CONNECTIONS, IDLE_CONNECTION_SECONDS, TimeUnit.SECONDS)
    val lastUse = Collections.synchronizedMap(WeakHashMap<Connection, Long>())
    // The calls whose request failed on a connection that had been idle for a probe's wait or longer.
    val failedAfterIdle = Collections.synchronizedMap(WeakHashMap<Call, Unit>())
    val dispatcher =
        Dispatcher(
            ThreadPoolExecutor(0, Int.MAX_VALUE, DISPATCHER_THREAD_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, SynchronousQueue()) { runnable ->
                Thread(runnable, "unidrive-http").apply { isDaemon = true }
            },
        ).apply {
            maxRequests = MAX_CALLS
            maxRequestsPerHost = MAX_CALLS
        }
    return HttpClient(OkHttp) {
        configure()
        engine {
            config {
                // OkHttp's default silently re-sends a request whose committed write lost its answer, which can
                // duplicate a create or turn a successful conditional write into a conflict. The providers' retry
                // ladders own every retry.
                retryOnConnectionFailure(false)
                if (lookup != null) dns(lookup)
                // Idle time starts when the call lets go of the connection: for a download, the end of its body.
                eventListener(
                    object : EventListener() {
                        override fun connectionReleased(
                            call: Call,
                            connection: Connection,
                        ) {
                            lastUse[connection] = System.nanoTime()
                        }
                    },
                )
                // The stale-connection recovery above; outermost so it sees what the others raise.
                addInterceptor { chain ->
                    val request = chain.request()
                    try {
                        chain.proceed(request)
                    } catch (e: IOException) {
                        val afterIdle = failedAfterIdle.remove(chain.call()) != null
                        if (!e.canBeSentAgain(request.method, chain.call().isCanceled())) throw e
                        // OkHttp has already retired the failed connection. The other idle ones are dropped only when
                        // it had been idle as long as a probe waits: a server closes idle connections together, while
                        // one reset in a burst says nothing about connections used a moment ago (#1364).
                        if (afterIdle) pool.evictAll()
                        chain.proceed(request)
                    }
                }
                // OkHttp's default `Accept-Encoding: gzip` would transparently decode content stored encoded,
                // so a staged download would write the wrong bytes and lose the length check. An explicit header stands.
                addInterceptor { chain ->
                    val request = chain.request()
                    if (request.header("Accept-Encoding") == null) {
                        chain.proceed(request.newBuilder().header("Accept-Encoding", "identity").build())
                    } else {
                        chain.proceed(request)
                    }
                }
                addNetworkInterceptor { chain ->
                    val connection = chain.connection()
                    val lastUseNanos = connection?.let { lastUse[it] }
                    if (connection != null && chain.request().method !in READ_METHODS) {
                        if (connection.probeFindsItClosed(lastUseNanos, onProbe = onProbe, probeAfterIdleNanos = probeAfterIdleNanos)) {
                            pool.evictAll()
                            runCatching { connection.socket().close() }
                            throw StaleConnectionException()
                        }
                    }
                    val sentAfterIdle = lastUseNanos != null && System.nanoTime() - lastUseNanos >= probeAfterIdleNanos
                    onFailure({ if (sentAfterIdle) failedAfterIdle[chain.call()] = Unit }) { chain.proceed(chain.request()) }
                }
                protocols(listOf(Protocol.HTTP_1_1))
                connectionPool(pool)
                dispatcher(dispatcher)
                socketFactory(rawSockets)
                when {
                    tlsSockets != null -> sslSocketFactory(tlsSockets, tlsSockets.trustManager)
                    tls != null -> sslSocketFactory(tls.socketFactory, tls.trustManager)
                }
                if (tls != null) hostnameVerifier { _, _ -> true }
            }
        }
    }
}

// Runs [send]; when it fails with an IOException, runs [note] and rethrows.
private inline fun <T> onFailure(
    note: () -> Unit,
    send: () -> T,
): T =
    try {
        send()
    } catch (e: IOException) {
        note()
        throw e
    }

// Raised before a byte of the request was written.
private class StaleConnectionException : IOException("the server had closed the pooled connection before the request was sent")

private val READ_METHODS = setOf("GET", "HEAD")

// Retry only an uncancelled call that either wrote nothing ([StaleConnectionException], any method) or is a read that failed on a connection-level error.
private fun IOException.canBeSentAgain(
    method: String,
    cancelled: Boolean,
): Boolean = !cancelled && (this is StaleConnectionException || (method in READ_METHODS && looksLikeDeadConnection()))

// An EOF or reset is how a server-closed connection shows; a timeout or refused/unreachable connect is not.
private fun IOException.looksLikeDeadConnection(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.take(6).any { t ->
        t is EOFException ||
            (
                t is SocketException &&
                    t !is ConnectException &&
                    t !is NoRouteToHostException &&
                    t !is BindException &&
                    t !is PortUnreachableException
            )
    } && generateSequence<Throwable>(this) { it.cause }.take(6).none { it is SocketTimeoutException }

// The probe OkHttp makes itself on connections idle for 10 s: a 1 ms read; end of stream or an error means the peer closed.
private fun Socket.isClosedByPeer(): Boolean {
    val before = soTimeout
    return try {
        soTimeout = 1
        getInputStream().read() // -1: the peer closed. A byte: data on an idle HTTP/1.1 connection is as unusable as an EOF
        true
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    } finally {
        runCatching { soTimeout = before }
    }
}

/**
 * Whether the probe finds this idle connection closed by the server, at [nowNanos] (tests pass a fixed time). Only
 * HTTP/1.1 is probed: an HTTP/2 connection has its own reader thread blocked in the very read the probe would make,
 * so the probe hangs, and it needs none (its reader sees the close or GOAWAY and the pool stops handing it out).
 */
internal fun Connection.probeFindsItClosed(
    lastUseNanos: Long?,
    nowNanos: Long = System.nanoTime(),
    onProbe: (() -> Unit)? = null,
    probeAfterIdleNanos: Long = PROBE_AFTER_IDLE_NANOS,
): Boolean {
    if (protocol() != Protocol.HTTP_1_1 || lastUseNanos == null) return false
    if (nowNanos - lastUseNanos < probeAfterIdleNanos) return false
    onProbe?.invoke()
    return socket().isClosedByPeer()
}

internal const val PROBE_AFTER_IDLE_NANOS = 10_000_000_000L
private const val MAX_IDLE_CONNECTIONS = 16

/**
 * How long a connection may sit idle in the pool: 75 s, longer than one poll interval (default 60 s plus up to 10%
 * jitter) so an idle daemon opens no TLS connection per poll, and below the 90 s after which Front Door is reported
 * (Microsoft Q&A, not product docs) to close an idle client connection.
 *
 * Vendor keep-alive limits are mostly undocumented: Cloudflare (Internxt) documents 400 s; Microsoft Graph, S3 and
 * Dropbox document none, and an AWS re:Post question reports S3 closing after 3 to 5 s. A server may therefore close
 * earlier; S3's factory lowers the probe to 2 s (`staleProbeAfterIdleMs`), and elsewhere the stale-connection
 * recovery above is the protection, this setting only makes that case rare.
 */
internal const val IDLE_CONNECTION_SECONDS = 75L
private const val MAX_CALLS = 64

// Twice [IDLE_CONNECTION_SECONDS]: at the 60 s poll interval a thread died just before the next poll needed it.
internal const val DISPATCHER_THREAD_KEEP_ALIVE_SECONDS = 150L
