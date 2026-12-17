package org.krost.unidrive.http

import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #1415 R2 on the shipping engine (OkHttp, [unidriveHttpClient]) and real sockets: a [SlowStreamException] thrown while a
 * body is read ends the call at once with that exception, the connection is closed rather than drained (the rest of a slow
 * body would take as long as the crawl it ends), and the next request goes out on a new connection.
 */
class SlowStreamCloseTest {
    @Test
    fun `a slow body ended by the gauge closes its connection and the next request dials a new one`() {
        val connections = AtomicInteger()
        val closedByClient = CountDownLatch(1)
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        thread(isDaemon = true, name = "slow-accept") {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                thread(isDaemon = true, name = "slow-conn") { trickle(s, closedByClient) }
            }
        }
        server.use {
            buildUnidriveHttpClient {}.use { client ->
                val url = "http://127.0.0.1:${server.localPort}/big"
                val started = System.nanoTime()
                val failure =
                    runBlocking {
                        runCatching {
                            client.prepareGet(url).execute { response ->
                                val channel = response.bodyAsChannel()
                                val buf = ByteArray(4096)
                                var got = 0
                                while (got < 8192) got += channel.readAvailable(buf).coerceAtLeast(0)
                                throw SlowStreamException(1.0, 2.0)
                            }
                        }.exceptionOrNull()
                    }
                val tookMs = (System.nanoTime() - started) / 1_000_000

                assertIs<SlowStreamException>(failure, "the gauge's exception reaches the caller unchanged: $failure")
                assertTrue(tookMs < 5_000, "the call ended at once, it did not drain the slow body: $tookMs ms")
                assertTrue(closedByClient.await(5, TimeUnit.SECONDS), "the server saw the connection closed")

                runBlocking { runCatching { client.prepareGet(url).execute { throw SlowStreamException(1.0, 2.0) } } }
                assertEquals(2, connections.get(), "the re-dial went out on a new connection")
            }
        }
    }

    // A response that announces 100 MB and sends 1 KiB every 10 ms until the client hangs up.
    private fun trickle(
        s: Socket,
        closed: CountDownLatch,
    ) {
        s.use {
            val input = s.getInputStream()
            var tail = 0
            while (tail != 0x0d0a0d0a) {
                val b = input.read()
                if (b < 0) return
                tail = (tail shl 8) or b
            }
            val out = s.getOutputStream()
            try {
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 100000000\r\n\r\n".toByteArray())
                val chunk = ByteArray(1024) { 7 }
                repeat(10_000) {
                    out.write(chunk)
                    out.flush()
                    Thread.sleep(10)
                }
            } catch (_: java.io.IOException) {
                closed.countDown()
            }
        }
    }
}
