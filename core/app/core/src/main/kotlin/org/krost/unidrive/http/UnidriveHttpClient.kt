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

/**
 * The one place that names the HTTP engine of the data plane (gkrost/unidrive-cli#566). Every Ktor client of the app (the S3,
 * OneDrive, Dropbox and Internxt providers, their sign-in clients) is built here, so that adding another engine jar to the class
 * path cannot change the engine of a client that named none (Ktor picks the first engine it finds).
 *
 * **Why OkHttp, not CIO.** CIO sends every request that is not a plain GET/HEAD, and every request under `HttpTimeout`, over a
 * connection of its own and closes it afterwards (`requiresDedicatedConnection`): 651 requests on 651 connections for the 323-file
 * transfer, a TCP and TLS handshake each (CIO's own TLS implementation, no session resumption). OkHttp keeps a connection pool, and
 * it maps all three timeouts of `HttpTimeout`: connect to the connect timeout, the socket (read-idle) timeout to its read and write
 * timeouts, the request timeout stays with the Ktor plugin. The JDK client behind `ktor-client-java` has no socket idle timeout,
 * which would have disabled the stall detection of downloads. The numbers are in the pull request.
 *
 * What the factory fixes, because the defaults would change behaviour:
 * - HTTP/1.1 only. OkHttp would negotiate h2 over TLS; h2 is gkrost/unidrive-cli#577 and needs its own measurement.
 * - One connection pool and one dispatcher for all calls of the client. Ktor derives an OkHttp client for every distinct
 *   timeout setting (a download is sized from its declared size) and gives each its own dispatcher unless told otherwise; the
 *   default dispatcher admits 5 calls per host, the retry budgets admit up to 16.
 * - The dispatcher's threads are daemons: an idle one must not keep a one-shot CLI process alive.
 * - Idle connections are dropped after [IDLE_CONNECTION_SECONDS], see there for what the vendors document.
 *
 * **A pooled connection the server closed (stale).** OkHttp has no reader on an idle connection, so it learns that the server
 * closed one only when it uses it (it probes a connection only after 10 s idle, and only for requests other than GET). The
 * request then fails with an EOF on zero bytes ("unexpected end of stream", `newline not found: limit=0`) or a reset, which CIO (a
 * fresh socket per request) never showed. OkHttp's own recovery, `retryOnConnectionFailure`, cannot stay on: it also re-sends a
 * body whose write was committed and whose answer was lost (see below). What the factory does instead retries only where the
 * request provably or harmlessly did not take effect:
 * - Before a request that cannot be sent again (any method but GET and HEAD) goes out on an HTTP/1.1 connection that has been
 *   idle for [PROBE_AFTER_IDLE_NANOS] (10 s, as long as OkHttp itself waits; at 50 ms the probe ran, and timed out, before nearly every
 *   request of a burst: 10,484 times in one, gkrost/unidrive-cli#1087) or more, a network interceptor probes it (a 1 ms read, the check OkHttp itself makes). A
 *   connection found closed is dropped, together with every other idle one (the server closes them together), and the request
 *   is sent again on a fresh connection: nothing of it was written, so this is safe for a PUT with a body too. A read is not
 *   probed: the next bullet recovers it, and the probe is not free (on Windows the 1 ms read waits for the next timer tick: 2
 *   to 16 ms measured on loopback, a blocked dispatcher thread per request). The idle time runs from the moment the connection
 *   went back to the pool, that is when the response body has been read (`connectionReleased`), not from the response headers.
 * - A GET or HEAD that fails before its answer on a connection-level error (EOF, reset; not a timeout, not a refused connect, not
 *   a cancellation) is sent once more on a fresh connection, idle connections dropped: reads have no effect to duplicate.
 * - Nothing else is retried: a body that was written and whose answer was lost surfaces to the providers' ladders as before.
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

/** Seams of the tests: the name lookup, a count of the probes that read a connection, and how long a connection idles before one (see [probeFindsItClosed]). */
internal fun buildUnidriveHttpClient(
    tls: ClientTls? = null,
    lookup: Dns? = null,
    onProbe: (() -> Unit)? = null,
    probeAfterIdleNanos: Long = PROBE_AFTER_IDLE_NANOS,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient {
    val pool = ConnectionPool(MAX_IDLE_CONNECTIONS, IDLE_CONNECTION_SECONDS, TimeUnit.SECONDS)
    val lastUse = Collections.synchronizedMap(WeakHashMap<Connection, Long>())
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
                // No transport-level retries: OkHttp's default silently re-sends a request whose committed write
                // lost the answer to a closed keep-alive connection, which can duplicate a create or turn a
                // successful conditional write into a conflict. The providers' retry ladders and the reconciliation
                // own every retry; a lost answer surfaces to them as the failure it was.
                retryOnConnectionFailure(false)
                if (lookup != null) dns(lookup)
                // The idle time of a pooled connection starts when the call that used it has let go of it: for a download that
                // is the end of its body, not the arrival of its headers.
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
                // The stale-connection recovery described above, outermost so that it sees what the others raise.
                addInterceptor { chain ->
                    val request = chain.request()
                    try {
                        chain.proceed(request)
                    } catch (e: IOException) {
                        if (!e.canBeSentAgain(request.method, chain.call().isCanceled())) throw e
                        pool.evictAll()
                        chain.proceed(request)
                    }
                }
                // The object's stored bytes, always: OkHttp's `Accept-Encoding: gzip` default would transparently
                // decode an answer whose content was stored encoded, so a staged download would write plaintext
                // for object bytes and lose the length check with it. A client that wants an encoding itself still
                // names it, and its choice stands.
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
                    if (connection != null && chain.request().method !in READ_METHODS) {
                        if (connection.probeFindsItClosed(lastUse[connection], onProbe = onProbe, probeAfterIdleNanos = probeAfterIdleNanos)) {
                            pool.evictAll()
                            runCatching { connection.socket().close() }
                            throw StaleConnectionException()
                        }
                    }
                    chain.proceed(chain.request())
                }
                protocols(listOf(Protocol.HTTP_1_1))
                connectionPool(pool)
                dispatcher(dispatcher)
                if (tls != null) sslSocketFactory(tls.socketFactory, tls.trustManager)
                if (tls != null) hostnameVerifier { _, _ -> true }
            }
        }
    }
}

/** Raised before a byte of the request was written: the pooled connection was found closed by the server. */
private class StaleConnectionException : IOException("the server had closed the pooled connection before the request was sent")

private val READ_METHODS = setOf("GET", "HEAD")

/**
 * Whether a request that failed with this may go out once more: not a cancelled call; a request nothing of which was written
 * ([StaleConnectionException]) of any method; a read that failed before its answer on a connection-level error.
 */
private fun IOException.canBeSentAgain(
    method: String,
    cancelled: Boolean,
): Boolean = !cancelled && (this is StaleConnectionException || (method in READ_METHODS && looksLikeDeadConnection()))

/** An EOF or a reset: how a connection the server closed shows. Not a timeout, not a refused or unreachable connect. */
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

/** The probe OkHttp makes itself on connections idle for 10 s: a 1 ms read; end of stream or an error means the peer closed. */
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
 * Whether the probe finds this idle connection closed by the server, at [nowNanos] (the tests pass a fixed time). Only an HTTP/1.1
 * connection is probed: it has no reader while it is idle. An HTTP/2 connection has a reader thread of its own, blocked in the very read
 * the probe would make, so the probe hangs on it (reproduced against a real HTTP/2 endpoint with the protocol list flipped,
 * gkrost/unidrive-cli#577). It needs no probe either: its reader sees the server's close or GOAWAY, and OkHttp's pool stops handing the
 * connection out (`Http2Connection.isHealthy`). The pin to HTTP/1.1 in [unidriveHttpClient] keeps HTTP/2 unreachable today; this keeps
 * the probe correct on the day the pin is lifted.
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
 * How long a connection may sit idle in the pool: 75 s. That is longer than one poll interval (the default `daemon_poll_seconds`
 * is 60, and the poller's jitter adds up to 10%: 66 s), so the connection a poll used is still pooled when the next one starts and
 * a daemon at idle opens no TLS connection per poll (gkrost/unidrive-cli#1082: 15 s here meant a handshake per minute). It stays
 * below the 90 s after which Front Door is reported to close an idle client connection, so the server rarely closes it first.
 * A poll interval above 75 s still pays a handshake per poll; the safety poll while a push channel is up (10 min) does too, and
 * keeping a connection warm for that long would only hold a socket the server closes.
 * What the vendors say (none of the four documents a keep-alive limit for the API it serves in the 5 to 30 s
 * range this setting used to live in; none documents one above 60 s either):
 * - Internxt answers through Cloudflare, which documents 400 s for a client connection and 900 s towards the origin
 *   (developers.cloudflare.com/fundamentals/reference/connection-limits).
 * - Microsoft Graph and the Entra token endpoint: Microsoft documents none. Front Door, a front end of Azure services, is
 *   reported by Microsoft Q&A answers (not by the product documentation) to close an idle client connection after 90 s.
 * - Amazon S3 documents none either; an AWS re:Post question reports 3 to 5 s on a real bucket (a user's observation, no
 *   figure from AWS). S3-compatible services (Scaleway, MinIO) set their own limits and are not documented to share one.
 * - Dropbox documents no keep-alive limit; its forum answers speak only of a one hour limit on a download.
 * So a server may close a connection in less than 75 s (S3 reportedly does in 3 to 5) and the pool cannot know unless a provider
 * says so: S3's factory lowers the probe to 2 s (`unidriveHttpClient`'s `staleProbeAfterIdleMs`), which covers that window;
 * for every other server the case is the stale-connection recovery above, which is why the setting is not the protection, only
 * a way to make that case rare. A shorter value costs a handshake for every request that follows a pause of more than that; a
 * longer one buys nothing on S3.
 */
internal const val IDLE_CONNECTION_SECONDS = 75L
private const val MAX_CALLS = 64

/**
 * How long an idle `unidrive-http` thread lives: twice [IDLE_CONNECTION_SECONDS]. At 60 s, the poll interval, a thread died just
 * before the next poll needed it and a new one was started for every poll (28 an hour, gkrost/unidrive-cli#1087).
 */
internal const val DISPATCHER_THREAD_KEEP_ALIVE_SECONDS = 150L
