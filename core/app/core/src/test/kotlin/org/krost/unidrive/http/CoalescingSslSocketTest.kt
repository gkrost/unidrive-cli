package org.krost.unidrive.http

import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.testing.LoopbackTls
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * #1365: an upload leaves in whole TLS records, not one record and one `send` per 8 KiB Okio segment. Counted on the
 * plain socket under the TLS layer (what `jdk.SocketWrite` sees), through the real client, over loopback TLS.
 */
class CoalescingSslSocketTest {
    private val size = 8L * 1024 * 1024

    private fun upload(gather: Boolean): IoCounts {
        val file = Files.createTempFile("ud-1365-up", ".bin")
        val bytes = kotlin.random.Random(7).nextBytes(size.toInt())
        Files.write(file, bytes)
        val counts = IoCounts()
        LoopbackTransferServer(getSize = 0).use { server ->
            buildUnidriveHttpClient(LoopbackTls.clientTls, rawSockets = CountingSocketFactory(counts), gatherTlsWrites = gather) {
                install(HttpTimeout)
            }.use { c ->
                runBlocking {
                    c.put("https://127.0.0.1:${server.port}/warm") { setBody("x") }.bodyAsText() // the handshake, outside the count
                    counts.reset()
                    c.put("https://127.0.0.1:${server.port}/up") { setBody(progressTrackingFileBody(file, size, UploadProgress(size))) }.bodyAsText()
                }
            }
            assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).toHex(), server.lastBodySha256.get())
        }
        Files.deleteIfExists(file)
        return counts
    }

    @Test
    fun `an upload leaves in whole TLS records and arrives intact`() {
        val counts = upload(gather = true)
        // 8 MiB in 16,367-byte records (TLS 1.3) is 513 sends, plus the request head and a short last record per flush.
        assertTrue(counts.averageWrite() >= 15_000, "average send ${counts.averageWrite()} bytes over ${counts.writes.get()} sends")
        assertTrue(counts.writes.get() <= size / 15_000 + 8, "${counts.writes.get()} sends for $size bytes")
    }

    @Test
    fun `without the gathering the same upload takes one send per Okio segment`() {
        // The control for the test above: it proves the count sees the difference.
        val counts = upload(gather = false)
        assertTrue(counts.averageWrite() < 9_000, "average send ${counts.averageWrite()} bytes over ${counts.writes.get()} sends")
    }

    @Test
    fun `requests with other timeouts still share one connection`() {
        // Ktor derives an OkHttp client per timeout setting; the pool reuses a connection only when the TLS socket
        // factories of both are the same object, so the factory is made once per client, not per derived OkHttp client.
        LoopbackTransferServer(getSize = 16).use { server ->
            buildUnidriveHttpClient(LoopbackTls.clientTls) { install(HttpTimeout) }.use { c ->
                runBlocking {
                    c.get("https://127.0.0.1:${server.port}/a").bodyAsText()
                    c.get("https://127.0.0.1:${server.port}/b") { timeout { socketTimeoutMillis = 30_000 } }.bodyAsText()
                    c.get("https://127.0.0.1:${server.port}/c") { timeout { requestTimeoutMillis = 30_000 } }.bodyAsText()
                }
            }
            assertEquals(1, server.connections.get())
        }
    }

    @Test
    fun `gathered writes reach the sink in whole blocks and a flush passes the rest on`() {
        val sink = RecordingSink()
        val out = CoalescingOutputStream(sink, 100)
        val data = ByteArray(1_000) { it.toByte() }
        var at = 0
        for (piece in listOf(30, 30, 30, 30, 250, 1, 99, 400)) {
            out.write(data, at, piece)
            at += piece
        }
        // Whole blocks only (the last write carried three at once); the 70 bytes left wait for more.
        assertEquals(listOf(100, 100, 100, 100, 100, 300), sink.writes)
        assertEquals(0, sink.flushes)
        out.write(data, at, 70)
        out.flush()
        assertEquals(listOf(100, 100, 100, 100, 100, 300, 100, 40), sink.writes)
        assertEquals(1, sink.flushes)
        assertContentEquals(data.copyOf(at + 70), sink.bytes.toByteArray())
    }

    @Test
    fun `a write of whole blocks goes through without a copy and keeps the remainder`() {
        val sink = RecordingSink()
        val out = CoalescingOutputStream(sink, 100)
        out.write(ByteArray(350), 0, 350)
        assertEquals(listOf(300), sink.writes)
        out.flush()
        assertEquals(listOf(300, 50), sink.writes)
        out.flush()
        assertEquals(listOf(300, 50), sink.writes, "an empty flush writes nothing")
    }

    @Test
    fun `a write that failed is not sent again by a later flush or close`() {
        val sink =
            object : OutputStream() {
                var writes = 0

                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                override fun write(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ) {
                    writes++
                    throw IOException("broken pipe")
                }
            }
        val out = CoalescingOutputStream(sink, 100)
        out.write(ByteArray(50), 0, 50)
        assertFailsWith<IOException> { out.write(ByteArray(50), 0, 50) }
        out.flush()
        out.close()
        assertEquals(1, sink.writes, "the failed block went to the sink once")
    }

    @Test
    fun `closing the socket drops gathered bytes that were never flushed`() {
        // The documented contract of CoalescingSslSocket.close: only a flush sends them (OkHttp always flushes).
        assertEquals(0, bytesTheServerReads(flushFirst = false))
    }

    @Test
    fun `a flush passes the gathered bytes on`() {
        // The control for the drop above, off the loopback: the JDK's TLS 1.3 server sends post-handshake tickets
        // that this client never reads, so its close runs over unread inbound data and is abortive there — a reset,
        // not a finish (#1159, nightly 48081443893 on Windows: the server read nothing of the flushed record; on
        // Linux the same shape with the reset forced reads 0 round after round). Whether a flushed write survives a
        // close is TCP close semantics, not this contract; the contract is direct on the sink:
        val sink = RecordingSink()
        val out = CoalescingOutputStream(sink, SEND_COALESCE_BYTES)
        out.write("hello".toByteArray(), 0, 5)
        assertEquals(emptyList<Int>(), sink.writes, "the gathered bytes wait for the flush")
        out.flush()
        assertEquals(listOf(5), sink.writes, "the control: a flushed write arrives")
    }

    private fun loopbackTlsServer(): ServerSocket =
        LoopbackTls.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))

    // Writes "hello" through a gathering socket, then closes it; what the server read before the end of the stream.
    private fun bytesTheServerReads(flushFirst: Boolean): Int =
        loopbackTlsServer().use { server ->
            val got = CompletableFuture<Int>()
            thread(isDaemon = true, name = "loopback-tls-count") { got.complete(runCatching { server.accept().use { countUntilEnd(it) } }.getOrDefault(-1)) }
            val socket = CoalescingSslSocketFactory(LoopbackTls.clientTls.socketFactory, LoopbackTls.trustAll).createSocket("127.0.0.1", server.localPort) as SSLSocket
            socket.startHandshake()
            socket.outputStream.write("hello".toByteArray())
            if (flushFirst) socket.outputStream.flush()
            socket.close()
            got.get(10, TimeUnit.SECONDS)
        }

    private fun countUntilEnd(s: Socket): Int {
        val input = s.getInputStream()
        val buf = ByteArray(64)
        var n = 0
        while (true) {
            val r = runCatching { input.read(buf) }.getOrDefault(-1)
            if (r < 0) return n
            n += r
        }
    }

    private class RecordingSink : OutputStream() {
        val writes = mutableListOf<Int>()
        val bytes = ByteArrayOutputStream()
        var flushes = 0

        override fun write(b: Int) {
            writes += 1
            bytes.write(b)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            writes += len
            bytes.write(b, off, len)
        }

        override fun flush() {
            flushes++
        }
    }
}
