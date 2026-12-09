package org.krost.unidrive.http

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.krost.unidrive.testing.LoopbackTls
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1372: on a TLS connection an Okio write timeout cannot stop an upload whose server stopped
 * reading. The timeout thread closes the TLS socket, the JDK's close waits for the output lock the blocked writer
 * holds, and so Okio's single watchdog thread blocks inside that close: the upload is not cut, and no other timeout
 * of the process fires until the upload watchdog recovers the call.
 */
class TlsStalledUploadCutTest {
    /** Plain sockets with [size]-byte kernel buffers, so a peer that stops reading blocks the writer within a few records. */
    private class SmallBufferSocketFactory(
        private val size: Int,
    ) : SocketFactory() {
        override fun createSocket(): Socket = Socket().apply { sendBufferSize = size; receiveBufferSize = size }

        override fun createSocket(
            host: String?,
            port: Int,
        ): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int,
        ): Socket = createSocket(host, port)

        override fun createSocket(
            host: InetAddress?,
            port: Int,
        ): Socket = createSocket().apply { connect(InetSocketAddress(host, port)) }

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int,
        ): Socket = createSocket(address, port)
    }

    /**
     * A TLS server on 127.0.0.1 that completes every handshake and then never reads another byte, so an uploading
     * peer blocks once the kernel buffers between them are full. The accepted sockets are held open until [close]:
     * a closed connection would fail the blocked write and spoil the stall.
     */
    private class StalledReaderServer : AutoCloseable {
        private val server =
            LoopbackTls.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                .apply { receiveBufferSize = KERNEL_BUFFER_BYTES }
        val port: Int get() = server.localPort
        private val accepted = mutableListOf<Socket>()

        init {
            thread(isDaemon = true, name = "stalled-reader-accept") {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    synchronized(accepted) { accepted += s }
                    thread(isDaemon = true, name = "stalled-reader-conn") {
                        // The handshake is the server's last participation; after it, it reads nothing.
                        runCatching { (s as SSLSocket).startHandshake() }
                    }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            synchronized(accepted) { accepted.toList() }.forEach { runCatching { it.close() } }
        }
    }

    /** A TLS server that handshakes and reads exactly [expectBytes] bytes while the peer is still connected. */
    private class ReadingServer(
        private val expectBytes: Int,
    ) : AutoCloseable {
        private val server = LoopbackTls.serverSocketFactory.createServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        private val accepted = mutableListOf<Socket>()
        private val done = CountDownLatch(1)

        val received = AtomicReference<ByteArray?>(null)
        val failure = AtomicReference<Throwable?>(null)

        init {
            thread(isDaemon = true, name = "reading-accept") {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    synchronized(accepted) { accepted += s }
                    thread(isDaemon = true, name = "reading-conn") {
                        try {
                            val tls = s as SSLSocket
                            tls.startHandshake()
                            received.set(tls.getInputStream().readNBytes(expectBytes))
                        } catch (e: Throwable) {
                            failure.set(e)
                        } finally {
                            done.countDown()
                        }
                    }
                }
            }
        }

        /** Waits until the server has finished its read, so the assertions cannot race it. */
        fun awaitRead(boundMs: Long) = done.await(boundMs, TimeUnit.MILLISECONDS)

        override fun close() {
            runCatching { server.close() }
            synchronized(accepted) { accepted.toList() }.forEach { runCatching { it.close() } }
        }
    }

    /** A stalled-upload client as a watched upload gets one: the engine's client, the policy's outer bounds, no watchdog. */
    private fun uploadClient() =
        buildUnidriveHttpClient(tls = LoopbackTls.clientTls, rawSockets = SmallBufferSocketFactory(KERNEL_BUFFER_BYTES)) {
            install(HttpTimeout) {
                connectTimeoutMillis = 5_000
                // Ktor maps socketTimeoutMillis onto OkHttp's read AND write timeout (OkHttpEngine.setupTimeoutAttributes),
                // which is how an upload's write timeout gets its value at all: a watched upload sets it to the outer
                // limit; the test shortens it, so the write cut runs at test scale.
                socketTimeoutMillis = WRITE_TIMEOUT_MS
            }
        }

    private fun stalledUpload(
        client: HttpClient,
        server: StalledReaderServer,
        boundMs: Long,
    ): Long =
        runBlocking {
            withTimeout(boundMs) {
                val startedAt = System.nanoTime()
                val failure =
                    assertFailsWith<IOException> {
                        client.put("https://127.0.0.1:${server.port}/stalled") {
                            // The request timeout a watched upload gets (the outer net, far above the write timeout);
                            // only the write timeout may cut a stalled upload here.
                            timeout { requestTimeoutMillis = OUTER_NET_MS }
                            setBody(progressTrackingBody(ByteArray(UPLOAD_BODY_BYTES), UploadProgress(UPLOAD_BODY_BYTES.toLong())))
                        }
                    }
                val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                assertTrue(
                    elapsedMs < CUT_BOUND_MS,
                    "the $WRITE_TIMEOUT_MS ms write timeout did not cut the stalled upload: failed after $elapsedMs ms (${failure.message})",
                )
                elapsedMs
            }
        }

    @Test
    fun `a_write_timeout_cuts_an_upload_whose_peer_stopped_reading`() {
        StalledReaderServer().use { server ->
            uploadClient().use { client -> stalledUpload(client, server, CALL_BOUND_MS) }
        }
    }

    @Test
    fun `after_a_write_timeout_cut_the_watchdog_cuts_a_second_stalled_upload`() {
        // The damage of the defect is not only the unclosed upload: Okio's one watchdog thread stays blocked inside
        // the close, so no other timeout of the process fires. A second stalled upload must still be cut.
        StalledReaderServer().use { server ->
            uploadClient().use { client ->
                stalledUpload(client, server, CALL_BOUND_MS)
                stalledUpload(client, server, CALL_BOUND_MS)
            }
        }
    }

    @Test
    fun `a_close_while_a_write_is_blocked_cuts_the_blocked_write`() {
        StalledReaderServer().use { server ->
            val factory = CoalescingSslSocketFactory(LoopbackTls.clientTls.socketFactory, LoopbackTls.trustAll)
            val plain = SmallBufferSocketFactory(KERNEL_BUFFER_BYTES).createSocket()
                .apply { connect(InetSocketAddress("127.0.0.1", server.port)) }
            val wrapped = factory.createSocket(plain, "127.0.0.1", server.port, true) as SSLSocket
            wrapped.startHandshake()
            val writeFailed = AtomicReference<Throwable?>(null)
            val wroteEverything = AtomicBoolean(false)
            val writerDone = CountDownLatch(1)
            thread(isDaemon = true, name = "stalled-writer") {
                try {
                    val out = wrapped.outputStream
                    val chunk = ByteArray(8 * 1024)
                    repeat(UPLOAD_BODY_BYTES / chunk.size) { out.write(chunk) }
                    wroteEverything.set(true)
                } catch (e: Throwable) {
                    writeFailed.set(e)
                } finally {
                    writerDone.countDown()
                }
            }
            // The writer fills the kernel buffers and blocks; it must not finish.
            assertTrue(!writerDone.await(BLOCK_WAIT_MS, TimeUnit.MILLISECONDS), "the writer should still be blocked")
            val closed = CountDownLatch(1)
            val closeFailure = AtomicReference<Throwable?>(null)
            thread(isDaemon = true, name = "timeout-close") {
                try {
                    wrapped.close()
                } catch (e: Throwable) {
                    closeFailure.set(e)
                } finally {
                    closed.countDown()
                }
            }
            try {
                assertTrue(closed.await(CLOSE_BOUND_MS, TimeUnit.MILLISECONDS), "the close did not return; it waits for the blocked writer")
                assertEquals(null, closeFailure.get(), "a close that cuts a blocked writer must not fail")
                assertTrue(writerDone.await(CLOSE_BOUND_MS, TimeUnit.MILLISECONDS), "the blocked write did not end")
                assertEquals(false, wroteEverything.get(), "the blocked write must not complete")
                val failure = writeFailed.get()
                assertTrue(failure is IOException, "the blocked write must fail, not vanish: $failure")
            } finally {
                // Never close the wrapper here: without the fix its close waits for the blocked writer and would hang
                // the test worker. Cutting the plain socket unblocks the writer, and with it the close.
                runCatching { plain.close() }
            }
        }
    }

    @Test
    fun `a_healthy_close_sends_what_was_flushed`() {
        // The guard for the healthy path: a close that finds no writer blocked must send what was flushed and must
        // not fail. The server reads the payload while the connection is open, and the client closes only once the
        // server has all of it: a close over inbound data the client never reads can be a reset, which may take the
        // bytes the peer has not read yet with it (gkrost/unidrive-cli#1159), so nothing here may depend on bytes
        // outliving the close. The server reads nothing after the payload, so the close is still taken with a peer
        // that does not read. Like the blocked-close test, the client's write, flush and close run on a daemon
        // thread behind a bounded latch, so even a regression that hangs the healthy close fails the guard instead
        // of wedging the test worker.
        ReadingServer(FLUSHED_BYTES).use { server ->
            val factory = CoalescingSslSocketFactory(LoopbackTls.clientTls.socketFactory, LoopbackTls.trustAll)
            val plain = SmallBufferSocketFactory(KERNEL_BUFFER_BYTES).createSocket()
                .apply { connect(InetSocketAddress("127.0.0.1", server.port)) }
            val wrapped = factory.createSocket(plain, "127.0.0.1", server.port, true) as SSLSocket
            wrapped.startHandshake()
            val payload = ByteArray(FLUSHED_BYTES) { it.toByte() }
            val closed = CountDownLatch(1)
            val clientFailure = AtomicReference<Throwable?>(null)
            thread(isDaemon = true, name = "healthy-writer-closer") {
                try {
                    val out = wrapped.outputStream
                    out.write(payload)
                    out.flush()
                    server.awaitRead(READ_BOUND_MS)
                    wrapped.close()
                } catch (e: Throwable) {
                    clientFailure.set(e)
                } finally {
                    closed.countDown()
                }
            }
            try {
                assertTrue(server.awaitRead(READ_BOUND_MS), "the server did not finish reading: ${server.failure.get()}")
                assertEquals(null, server.failure.get(), "the server failed: ${server.failure.get()}")
                assertEquals(payload.toList(), server.received.get()?.toList(), "the flushed bytes did not reach the peer")
                assertTrue(closed.await(CLOSE_BOUND_MS, TimeUnit.MILLISECONDS), "the healthy write, flush and close did not return")
                assertEquals(null, clientFailure.get(), "a healthy write, flush and close must not fail: ${clientFailure.get()}")
                assertTrue(plain.isClosed, "the healthy close left its socket open")
            } finally {
                runCatching { plain.close() }
            }
        }
    }

    private companion object {
        /** Kernel buffers small enough that a non-reading peer blocks the writer within a few TLS records. */
        const val KERNEL_BUFFER_BYTES = 16 * 1024

        /** Far above what fits the buffers, so the upload's write really blocks. */
        const val UPLOAD_BODY_BYTES = 2 * 1024 * 1024

        const val WRITE_TIMEOUT_MS = 2_000L

        /** What the cut must beat: the write timeout plus generous slack for a loaded machine. */
        const val CUT_BOUND_MS = 10_000L

        /** The test's own bound for a whole stalled call; without the fix the call never returns inside it. */
        const val CALL_BOUND_MS = 20_000L

        /** The request timeout a watched upload gets: far above everything the test waits for. */
        const val OUTER_NET_MS = 600_000L

        /** Long enough for the writer to reach the blocked send, short enough to keep the suite fast. */
        const val BLOCK_WAIT_MS = 500L

        /** How long the close and the blocked write may take once the cut path works. */
        const val CLOSE_BOUND_MS = 6_000L

        /** How long the reading server of the healthy-close test may take for its read. */
        const val READ_BOUND_MS = 10_000L

        /** Below the kernel buffers, so the flushed write and the close never block. */
        const val FLUSHED_BYTES = 4_096
    }
}
