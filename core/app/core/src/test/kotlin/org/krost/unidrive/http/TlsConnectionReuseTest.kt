package org.krost.unidrive.http

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.testing.LoopbackTls
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1364: a transfer burst over TLS, counted in TLS connections (each one a full handshake). A daemon
 * profile showed TLS 1.3 key exchange in 8 % of the Java samples during a 323-file upload and cold reads, with connection
 * resets in the same run. A burst at concurrency [WORKERS] should need about that many connections, plus one for each
 * connection the server reset.
 */
class TlsConnectionReuseTest {
    /** A keep-alive HTTP/1.1 server over TLS on loopback; a GET of a path in [resetOnce] is answered with a reset, once. */
    private class TlsServer(
        private val resetOnce: Set<String>,
    ) : AutoCloseable {
        private val server = LoopbackTls.serverSocketFactory.createServerSocket(0, 64, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        val accepted = AtomicInteger()
        val resets = AtomicInteger()
        private val resetDone = Collections.synchronizedSet(mutableSetOf<String>())
        private val sockets = Collections.synchronizedList(mutableListOf<Socket>())

        init {
            thread(isDaemon = true, name = "tls-accept") {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    sockets += s
                    accepted.incrementAndGet()
                    thread(isDaemon = true, name = "tls-conn") { runCatching { serve(s) } }
                }
            }
        }

        private fun serve(s: Socket) {
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()
            while (true) {
                val head = readHead(input) ?: return
                val (method, path) = head.first().split(' ').let { it[0] to it[1] }
                val length = head.firstOrNull { it.startsWith("content-length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                input.readNBytes(length)
                if (method == "GET" && path in resetOnce && resetDone.add(path)) {
                    resets.incrementAndGet()
                    s.setSoLinger(true, 0)
                    s.close()
                    return
                }
                val body = if (method == "GET") ByteArray(GET_BODY_BYTES) { 'x'.code.toByte() } else "{}".toByteArray()
                output.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray() + body)
                output.flush()
            }
        }

        private fun readHead(input: InputStream): List<String>? {
            val lines = mutableListOf<String>()
            val line = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) {
                    val text = line.toString().trimEnd('\r')
                    line.setLength(0)
                    if (text.isEmpty()) return lines
                    lines += text
                } else {
                    line.append(c.toChar())
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            sockets.forEach { runCatching { it.close() } }
        }
    }

    private fun client(): HttpClient =
        buildUnidriveHttpClient(tls = LoopbackTls.clientTls) {
            install(HttpTimeout) {
                connectTimeoutMillis = 5_000
                socketTimeoutMillis = 10_000
                requestTimeoutMillis = 60_000
            }
        }

    /** [count] requests by [WORKERS] workers taking the next index in turn. */
    private fun burst(
        count: Int,
        request: suspend (Int) -> Unit,
    ) = runBlocking(Dispatchers.IO) {
        val next = AtomicInteger()
        (1..WORKERS)
            .map {
                async {
                    while (true) {
                        val i = next.getAndIncrement()
                        if (i >= count) break
                        request(i)
                    }
                }
            }.awaitAll()
    }

    @Test
    fun `an upload and read burst with resets opens about one TLS connection per worker and per reset`() {
        // A reset now and then, spread over the reads, as in the profiled run.
        val resetPaths = (1..RESETS).map { "/read/${it * GETS / (RESETS + 1)}" }.toSet()
        TlsServer(resetPaths).use { server ->
            client().use { c ->
                val base = "https://127.0.0.1:${server.port}"
                val body = ByteArray(PUT_BODY_BYTES) { 'u'.code.toByte() }
                burst(PUTS) { i -> assertEquals(200, c.put("$base/write/$i") { setBody(body) }.status.value) }
                // Size-based request timeouts as the downloads set them: more distinct values than Ktor caches OkHttp clients for.
                burst(GETS) { i ->
                    val answer = c.get("$base/read/$i") { timeout { requestTimeoutMillis = 60_000L + i % 16 } }
                    assertEquals(GET_BODY_BYTES, answer.bodyAsText().length)
                }
            }
            println("#1364 burst: ${PUTS + GETS} requests at concurrency $WORKERS, ${server.resets.get()} resets, ${server.accepted.get()} TLS connections")
            assertEquals(RESETS, server.resets.get(), "every injected reset happened")
            assertTrue(
                server.accepted.get() <= WORKERS + RESETS + MARGIN,
                "${PUTS + GETS} requests at concurrency $WORKERS with $RESETS resets opened ${server.accepted.get()} TLS connections",
            )
        }
    }

    private companion object {
        const val WORKERS = 8
        const val PUTS = 300
        const val GETS = 600
        const val RESETS = 6
        const val MARGIN = 4
        const val PUT_BODY_BYTES = 4096
        const val GET_BODY_BYTES = 2048
    }
}
