package org.krost.unidrive.internxt

import io.socket.engineio.client.EngineIOException
import java.net.ConnectException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1083: an endpoint that refuses every attempt was retried by socket.io every 60 s for ever
 * (about 780 thread starts in 2 h). One named test per invariant; if one is removed or loosened, that part of
 * the backoff regresses silently.
 */
class NotificationsClientParkTest {
    private class FakeSocket(
        val token: String,
        private val failConnect: Boolean = false,
    ) : NotificationsSocket {
        private val listeners = mutableMapOf<String, MutableList<(List<Any?>) -> Unit>>()
        var connectCalls = 0
        var closed = false

        override fun on(
            event: String,
            listener: (List<Any?>) -> Unit,
        ) {
            listeners.getOrPut(event) { mutableListOf() } += listener
        }

        override fun connect() {
            connectCalls++
            check(!failConnect) { "connect failed" }
        }

        override fun close() {
            closed = true
        }

        fun emit(
            event: String,
            vararg args: Any?,
        ) = listeners[event].orEmpty().toList().forEach { it(args.toList()) }
    }

    /** [failCreateAt] / [failConnectAt]: the 1-based `create` call that throws, or whose socket throws on `connect`. */
    private class Harness(
        failCreateAt: Int = 0,
        failConnectAt: Int = 0,
    ) {
        val sockets = mutableListOf<FakeSocket>()
        var creates = 0
        val delayed = mutableListOf<Pair<Long, Runnable>>()
        var shutdowns = 0
        val client =
            NotificationsClient(
                notificationsUrl = "https://example.invalid",
                tokenSupplier = { "fresh" },
                onRemoteChange = {},
                socketFactory = { _, token ->
                    check(++creates != failCreateAt) { "create failed" }
                    FakeSocket(token, failConnect = creates == failConnectAt).also { sockets += it }
                },
                scheduler =
                    object : NotificationsScheduler {
                        override fun execute(task: Runnable) = task.run()

                        override fun schedule(
                            delayMs: Long,
                            task: Runnable,
                        ) {
                            delayed += delayMs to task
                        }

                        override fun shutdown() {
                            shutdowns++
                        }
                    },
            )
        val socket get() = sockets.last()

        fun refuse(times: Int) = repeat(times) { socket.emit("connect_error", EngineIOException("websocket error", ConnectException("refused"))) }

        /** Runs the one scheduled probe and returns the wait it was scheduled with. */
        fun runProbe(): Long {
            val (waitMs, task) = delayed.removeAt(0)
            task.run()
            return waitMs
        }
    }

    @Test
    fun `repeated refusals stop socket io's retry loop and park the client`() {
        val h = Harness()
        h.client.connect("token-0")

        h.refuse(NotificationsClient.PARK_AFTER_ATTEMPTS - 1)
        assertFalse(h.socket.closed, "below the threshold socket.io's own backoff runs")
        assertTrue(h.delayed.isEmpty())

        h.refuse(1)
        assertTrue(h.socket.closed, "the retry loop is stopped")
        assertEquals(listOf(NotificationsClient.REFRESH_MIN_INTERVAL_MS), h.delayed.map { it.first })
    }

    @Test
    fun `the wait between probes doubles with each refusal up to 15 minutes and stays there`() {
        val h = Harness()
        h.client.connect("token-0")
        h.refuse(NotificationsClient.PARK_AFTER_ATTEMPTS)

        val waits =
            (1..8).map {
                val wait = h.runProbe()
                h.refuse(1)
                wait
            }

        val min = NotificationsClient.REFRESH_MIN_INTERVAL_MS
        val max = NotificationsClient.REFRESH_MAX_INTERVAL_MS
        assertEquals(listOf(min, 2 * min, 4 * min, 8 * min, max, max, max, max), waits)
        assertEquals(9, h.sockets.size, "one new socket per probe, none in between")
        assertTrue(h.sockets.all { it.token == "token-0" })
    }

    @Test
    fun `a connect resets the wait to the first step`() {
        val h = Harness()
        h.client.connect("token-0")
        h.refuse(NotificationsClient.PARK_AFTER_ATTEMPTS)
        h.runProbe()
        h.refuse(1)
        h.runProbe()
        h.socket.emit("connect")

        h.refuse(NotificationsClient.PARK_AFTER_ATTEMPTS)

        assertEquals(NotificationsClient.REFRESH_MIN_INTERVAL_MS, h.delayed.last().first)
    }

    @Test
    fun `a probe that runs after disconnect opens no socket`() {
        val h = Harness()
        h.client.connect("token-0")
        h.refuse(NotificationsClient.PARK_AFTER_ATTEMPTS)

        h.client.disconnect()
        h.runProbe()

        assertEquals(1, h.sockets.size)
        assertEquals(1, h.sockets.single().connectCalls)
    }

    @Test
    fun `authentication rejections are never parked`() {
        val h = Harness()
        h.client.connect("token-0")

        repeat(NotificationsClient.PARK_AFTER_ATTEMPTS * 2) {
            h.socket.emit("connect_error", EngineIOException("websocket error", java.net.ProtocolException("Expected HTTP 101 response but was '401 Unauthorized'")))
        }

        assertTrue(h.delayed.isEmpty(), "no parked probe was scheduled")
        assertEquals(2, h.sockets.size, "one rebuild with the refreshed token (the refresh window), nothing else")
        assertFalse(h.socket.closed)
    }

    @Test
    fun `a probe whose socket cannot be built is tried again after the longest wait`() {
        val h = Harness(failCreateAt = 2)
        h.client.connect("token-0")
        h.refuse(NotificationsClient.PARK_AFTER_ATTEMPTS)

        h.runProbe()
        assertEquals(1, h.sockets.size, "the probe threw before it had a socket")

        assertEquals(NotificationsClient.REFRESH_MAX_INTERVAL_MS, h.runProbe())
        assertEquals(2, h.sockets.size)
        assertEquals(1, h.socket.connectCalls, "the next probe built a socket and connected it")
    }

    @Test
    fun `a probe whose connect throws closes that socket and is tried again after the longest wait`() {
        val h = Harness(failConnectAt = 2)
        h.client.connect("token-0")
        h.refuse(NotificationsClient.PARK_AFTER_ATTEMPTS)

        h.runProbe()
        assertTrue(h.sockets[1].closed, "the socket that never connected is released")

        assertEquals(NotificationsClient.REFRESH_MAX_INTERVAL_MS, h.runProbe())
        assertEquals(3, h.sockets.size)
        assertEquals(1, h.socket.connectCalls, "the next probe built a socket and connected it")
    }
}
