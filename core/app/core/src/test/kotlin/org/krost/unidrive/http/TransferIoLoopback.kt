package org.krost.unidrive.http

import org.krost.unidrive.testing.LoopbackTls
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlin.concurrent.thread

/** Calls and bytes of the plain sockets' reads and writes: what the kernel sees (#1365). */
internal class IoCounts {
    val writes = AtomicLong()
    val writeBytes = AtomicLong()
    val reads = AtomicLong()
    val readBytes = AtomicLong()

    fun reset() = listOf(writes, writeBytes, reads, readBytes).forEach { it.set(0) }

    fun averageWrite(): Long = if (writes.get() == 0L) 0 else writeBytes.get() / writes.get()

    fun averageRead(): Long = if (reads.get() == 0L) 0 else readBytes.get() / reads.get()
}

internal class CountingInput(
    input: InputStream,
    private val counts: IoCounts,
) : FilterInputStream(input) {
    override fun read(): Int = super.read().also { if (it >= 0) count(1) }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int = `in`.read(b, off, len).also { if (it > 0) count(it) }

    private fun count(n: Int) {
        counts.reads.incrementAndGet()
        counts.readBytes.addAndGet(n.toLong())
    }
}

internal class CountingOutput(
    out: OutputStream,
    private val counts: IoCounts,
) : FilterOutputStream(out) {
    override fun write(b: Int) {
        out.write(b)
        counts.writes.incrementAndGet()
        counts.writeBytes.incrementAndGet()
    }

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        out.write(b, off, len)
        counts.writes.incrementAndGet()
        counts.writeBytes.addAndGet(len.toLong())
    }
}

/** A plain JDK socket whose reads and writes are counted. [socketBuffer] > 0 sets SO_SNDBUF and SO_RCVBUF. */
internal class CountingPlainSocket(
    private val counts: IoCounts,
    socketBuffer: Int = 0,
) : Socket() {
    private var input: InputStream? = null
    private var output: OutputStream? = null

    init {
        if (socketBuffer > 0) {
            sendBufferSize = socketBuffer
            receiveBufferSize = socketBuffer
        }
    }

    @Synchronized
    override fun getInputStream(): InputStream = input ?: CountingInput(super.getInputStream(), counts).also { input = it }

    @Synchronized
    override fun getOutputStream(): OutputStream = output ?: CountingOutput(super.getOutputStream(), counts).also { output = it }
}

/** Plain sockets of [CountingPlainSocket]. */
internal class CountingSocketFactory(
    private val counts: IoCounts,
    private val socketBuffer: Int = 0,
) : SocketFactory() {
    override fun createSocket(): Socket = CountingPlainSocket(counts, socketBuffer)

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
 * An HTTP/1.1 keep-alive server over TLS on 127.0.0.1. A request's body is read to its Content-Length and hashed
 * ([lastBodySha256], [received]); a GET is answered with [getSize] bytes of [payload] repeated, written 256 KiB at a time.
 */
internal class LoopbackTransferServer(
    private val getSize: Long,
) : AutoCloseable {
    val payload: ByteArray = kotlin.random.Random(1365).nextBytes(256 * 1024)
    val received = AtomicLong()
    val connections = AtomicInteger()
    val lastBodySha256 = AtomicReference<String?>(null)
    private val server = LoopbackTls.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    val port: Int = server.localPort

    init {
        thread(isDaemon = true, name = "loopback-transfer-accept") {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                thread(isDaemon = true, name = "loopback-transfer-conn") { runCatching { serve(s) } }
            }
        }
    }

    /** What a GET returns, for a check of the downloaded bytes. */
    fun expectedSha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var left = getSize
        while (left > 0) {
            val n = minOf(payload.size.toLong(), left).toInt()
            digest.update(payload, 0, n)
            left -= n
        }
        return digest.digest().toHex()
    }

    private fun serve(s: Socket) {
        s.use {
            val input = BufferedInputStream(s.getInputStream(), 256 * 1024)
            val out = s.getOutputStream()
            while (true) {
                val head = readHead(input) ?: return
                val length =
                    head.lineSequence().firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                        ?.substringAfter(':')?.trim()?.toLong() ?: 0L
                if (!drain(input, length)) return
                if (head.substringBefore(' ') == "GET") answerGet(out) else answerPut(out)
                out.flush()
            }
        }
    }

    // Reads and hashes a body of [length] bytes; false when the connection ended first.
    private fun drain(
        input: InputStream,
        length: Long,
    ): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) return false
            digest.update(buf, 0, n)
            left -= n
        }
        received.addAndGet(length)
        if (length > 0) lastBodySha256.set(digest.digest().toHex())
        return true
    }

    private fun answerGet(out: OutputStream) {
        out.write("HTTP/1.1 200 OK\r\nContent-Length: $getSize\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray())
        var sent = 0L
        while (sent < getSize) {
            val n = minOf(payload.size.toLong(), getSize - sent).toInt()
            out.write(payload, 0, n)
            sent += n
        }
    }

    private fun answerPut(out: OutputStream) {
        out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Type: application/json\r\n\r\n{}".toByteArray())
    }

    private fun readHead(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            sb.append(c.toChar())
            if (sb.endsWith("\r\n\r\n")) return sb.toString()
        }
    }

    override fun close() = server.close()
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
