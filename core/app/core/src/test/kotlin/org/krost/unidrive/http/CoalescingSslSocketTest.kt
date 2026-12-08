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
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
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
