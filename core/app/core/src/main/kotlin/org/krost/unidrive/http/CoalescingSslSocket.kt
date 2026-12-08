package org.krost.unidrive.http

import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketOption
import java.nio.channels.SocketChannel
import java.security.KeyStore
import java.util.function.BiFunction
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/*
 * The size in which an upload's bytes meet the kernel (#1365).
 *
 * Okio, under OkHttp, writes to a socket one 8 KiB segment at a time, and the JDK makes every write to a TLS socket its
 * own record and its own `send`: 1 GiB going up is about 131,000 records and sends. [CoalescingSslSocket] gathers the
 * writes into [SEND_COALESCE_BYTES] before they reach the TLS layer, which then sends full records: half the records and
 * sends for the same bytes. Every flush the HTTP client makes still reaches the wire at once (request headers, the end
 * of a body), so nothing waits in the buffer for more data.
 *
 * No timeout changes: a write still blocks in the socket once its send buffer is full, so the upload watchdog, which
 * counts what the body handed to the client, sees a stall as before (at most [SEND_COALESCE_BYTES] later).
 */

/**
 * The application bytes the JDK puts in one TLS 1.3 record: 2^14 less 16 of padding room and the content type byte.
 * A TLS 1.2 record holds 2^14, so a multiple of this fills whole records in both.
 */
internal const val TLS_RECORD_PAYLOAD_BYTES = 16_384 - 16 - 1

/** What [CoalescingSslSocket] gathers before a write reaches the TLS layer: four full records. */
internal const val SEND_COALESCE_BYTES = 4 * TLS_RECORD_PAYLOAD_BYTES

/**
 * Gathers writes into whole [size]-byte blocks before they reach [sink]; a write of a whole block or more goes on in
 * whole blocks without a copy. [flush] passes on what is gathered, then flushes [sink].
 */
internal class CoalescingOutputStream(
    sink: OutputStream,
    size: Int,
) : FilterOutputStream(sink) {
    private val buffer = ByteArray(size)
    private var count = 0

    @Synchronized
    override fun write(b: Int) {
        buffer[count++] = b.toByte()
        if (count == buffer.size) drain()
    }

    @Synchronized
    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        java.util.Objects.checkFromIndexSize(off, len, b.size)
        var from = off
        var left = len
        while (left > 0) {
            if (count == 0 && left >= buffer.size) {
                val whole = left - left % buffer.size
                out.write(b, from, whole)
                from += whole
                left -= whole
                continue
            }
            val n = minOf(left, buffer.size - count)
            System.arraycopy(b, from, buffer, count, n)
            count += n
            from += n
            left -= n
            if (count == buffer.size) drain()
        }
    }

    @Synchronized
    override fun flush() {
        drain()
        out.flush()
    }

    // FilterOutputStream.close flushes, then closes the sink.

    private fun drain() {
        if (count == 0) return
        // Emptied first: a failed write leaves the connection unusable anyway, and must not be written again by close.
        val n = count
        count = 0
        out.write(buffer, 0, n)
    }
}

/**
 * The TLS sockets of the data plane: [delegate]'s, with their writes gathered (see [CoalescingSslSocket]).
 * [trustManager] is [delegate]'s trust, which OkHttp needs alongside it.
 */
internal class CoalescingSslSocketFactory(
    private val delegate: SSLSocketFactory,
    val trustManager: X509TrustManager,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(
        s: Socket?,
        host: String?,
        port: Int,
        autoClose: Boolean,
    ): Socket = wrap(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(
        host: String?,
        port: Int,
    ): Socket = wrap(delegate.createSocket(host, port))

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = wrap(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(
        host: InetAddress?,
        port: Int,
    ): Socket = wrap(delegate.createSocket(host, port))

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = wrap(delegate.createSocket(address, port, localAddress, localPort))

    private fun wrap(socket: Socket): Socket = if (socket is SSLSocket) CoalescingSslSocket(socket) else socket

    companion object {
        /**
         * The JVM's own trust (the `javax.net.ssl.*` properties, `Windows-ROOT` on the Windows launchers) with gathered
         * writes: what OkHttp builds when given no factory. One for the process, as OkHttp's is (Ktor derives every client
         * from one prototype that holds it), so TLS sessions are still resumed across clients and the connection pool,
         * which compares the factory of two addresses, still reuses a connection across a client's timeout variants.
         */
        val platform: CoalescingSslSocketFactory by lazy {
            val trust =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
                    .trustManagers.filterIsInstance<X509TrustManager>().single()
            val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            CoalescingSslSocketFactory(context.socketFactory, trust)
        }
    }
}

/**
 * [delegate] with its output gathered into [SEND_COALESCE_BYTES] (see [CoalescingOutputStream]); everything else is
 * [delegate]'s own. The JDK makes every write to a TLS socket at least one record and one `send`, and the HTTP client
 * writes in 8 KiB segments.
 *
 * [close] and [shutdownOutput] drop gathered bytes that were never flushed, as closing a socket drops what Okio's own
 * buffer above it holds; only a flush sends them. A caller that writes, does not flush and closes loses up to
 * [SEND_COALESCE_BYTES]. OkHttp never does that: it flushes the request head and the end of every body, closes only an
 * idle connection or one it gave up on, and Okio flushes before it half-closes. The close does not flush on purpose: it
 * is called on a connection that is idle or given up on (by Okio's one watchdog thread on a timeout), and a flush there
 * would wait for the stream's lock, which a blocked writer holds, or for a peer that stopped reading.
 *
 * After a close, a write that only fills the buffer still succeeds; the next drain or flush fails, at most
 * [SEND_COALESCE_BYTES] later.
 */
@Suppress("TooManyFunctions") // a socket has that many; each one is the delegate's
internal class CoalescingSslSocket(
    private val delegate: SSLSocket,
) : SSLSocket() {
    private var output: OutputStream? = null

    @Synchronized
    override fun getOutputStream(): OutputStream = output ?: CoalescingOutputStream(delegate.outputStream, SEND_COALESCE_BYTES).also { output = it }

    override fun getInputStream(): InputStream = delegate.inputStream

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun getEnabledCipherSuites(): Array<String> = delegate.enabledCipherSuites

    override fun setEnabledCipherSuites(suites: Array<String>?) {
        delegate.enabledCipherSuites = suites
    }

    override fun getSupportedProtocols(): Array<String> = delegate.supportedProtocols

    override fun getEnabledProtocols(): Array<String> = delegate.enabledProtocols

    override fun setEnabledProtocols(protocols: Array<String>?) {
        delegate.enabledProtocols = protocols
    }

    override fun getSession(): SSLSession = delegate.session

    override fun getHandshakeSession(): SSLSession? = delegate.handshakeSession

    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener?) = delegate.addHandshakeCompletedListener(listener)

    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener?) = delegate.removeHandshakeCompletedListener(listener)

    override fun startHandshake() = delegate.startHandshake()

    override fun setUseClientMode(mode: Boolean) {
        delegate.useClientMode = mode
    }

    override fun getUseClientMode(): Boolean = delegate.useClientMode

    override fun setNeedClientAuth(need: Boolean) {
        delegate.needClientAuth = need
    }

    override fun getNeedClientAuth(): Boolean = delegate.needClientAuth

    override fun setWantClientAuth(want: Boolean) {
        delegate.wantClientAuth = want
    }

    override fun getWantClientAuth(): Boolean = delegate.wantClientAuth

    override fun setEnableSessionCreation(flag: Boolean) {
        delegate.enableSessionCreation = flag
    }

    override fun getEnableSessionCreation(): Boolean = delegate.enableSessionCreation

    override fun getSSLParameters(): SSLParameters = delegate.sslParameters

    override fun setSSLParameters(params: SSLParameters?) {
        delegate.sslParameters = params
    }

    override fun getApplicationProtocol(): String? = delegate.applicationProtocol

    override fun getHandshakeApplicationProtocol(): String? = delegate.handshakeApplicationProtocol

    override fun setHandshakeApplicationProtocolSelector(selector: BiFunction<SSLSocket, MutableList<String>, String>?) {
        delegate.handshakeApplicationProtocolSelector = selector
    }

    override fun getHandshakeApplicationProtocolSelector(): BiFunction<SSLSocket, MutableList<String>, String>? = delegate.handshakeApplicationProtocolSelector

    override fun connect(endpoint: SocketAddress?) = delegate.connect(endpoint)

    override fun connect(
        endpoint: SocketAddress?,
        timeout: Int,
    ) = delegate.connect(endpoint, timeout)

    override fun bind(bindpoint: SocketAddress?) = delegate.bind(bindpoint)

    override fun getInetAddress(): InetAddress? = delegate.inetAddress

    override fun getLocalAddress(): InetAddress? = delegate.localAddress

    override fun getPort(): Int = delegate.port

    override fun getLocalPort(): Int = delegate.localPort

    override fun getRemoteSocketAddress(): SocketAddress? = delegate.remoteSocketAddress

    override fun getLocalSocketAddress(): SocketAddress? = delegate.localSocketAddress

    override fun getChannel(): SocketChannel? = delegate.channel

    override fun setTcpNoDelay(on: Boolean) {
        delegate.tcpNoDelay = on
    }

    override fun getTcpNoDelay(): Boolean = delegate.tcpNoDelay

    override fun setSoLinger(
        on: Boolean,
        linger: Int,
    ) = delegate.setSoLinger(on, linger)

    override fun getSoLinger(): Int = delegate.soLinger

    override fun sendUrgentData(data: Int) = delegate.sendUrgentData(data)

    override fun setOOBInline(on: Boolean) {
        delegate.oobInline = on
    }

    override fun getOOBInline(): Boolean = delegate.oobInline

    override fun setSoTimeout(timeout: Int) {
        delegate.soTimeout = timeout
    }

    override fun getSoTimeout(): Int = delegate.soTimeout

    override fun setSendBufferSize(size: Int) {
        delegate.sendBufferSize = size
    }

    override fun getSendBufferSize(): Int = delegate.sendBufferSize

    override fun setReceiveBufferSize(size: Int) {
        delegate.receiveBufferSize = size
    }

    override fun getReceiveBufferSize(): Int = delegate.receiveBufferSize

    override fun setKeepAlive(on: Boolean) {
        delegate.keepAlive = on
    }

    override fun getKeepAlive(): Boolean = delegate.keepAlive

    override fun setTrafficClass(tc: Int) {
        delegate.trafficClass = tc
    }

    override fun getTrafficClass(): Int = delegate.trafficClass

    override fun setReuseAddress(on: Boolean) {
        delegate.reuseAddress = on
    }

    override fun getReuseAddress(): Boolean = delegate.reuseAddress

    override fun close() = delegate.close()

    override fun shutdownInput() = delegate.shutdownInput()

    override fun shutdownOutput() = delegate.shutdownOutput()

    override fun toString(): String = delegate.toString()

    override fun isConnected(): Boolean = delegate.isConnected

    override fun isBound(): Boolean = delegate.isBound

    override fun isClosed(): Boolean = delegate.isClosed

    override fun isInputShutdown(): Boolean = delegate.isInputShutdown

    override fun isOutputShutdown(): Boolean = delegate.isOutputShutdown

    override fun setPerformancePreferences(
        connectionTime: Int,
        latency: Int,
        bandwidth: Int,
    ) = delegate.setPerformancePreferences(connectionTime, latency, bandwidth)

    override fun <T : Any?> setOption(
        name: SocketOption<T>?,
        value: T,
    ): Socket {
        delegate.setOption(name, value)
        return this
    }

    override fun <T : Any?> getOption(name: SocketOption<T>?): T = delegate.getOption(name)

    override fun supportedOptions(): MutableSet<SocketOption<*>> = delegate.supportedOptions()
}
