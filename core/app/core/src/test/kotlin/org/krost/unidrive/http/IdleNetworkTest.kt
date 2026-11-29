package org.krost.unidrive.http

import okhttp3.Connection
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Route
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1082 / #1087: what the HTTP client costs a daemon that is idle between two polls.
 * The numbers are asserted as constants: a test that waited out a real poll interval would be a sleep.
 */
class IdleNetworkTest {
    // The default `daemon_poll_seconds`, and the +10% the poller's jitter can add to one sleep.
    private val pollSeconds = 60L
    private val longestPollSleepSeconds = pollSeconds + pollSeconds / 10

    @Test
    fun `the pool keeps a connection across one poll interval`() {
        assertTrue(
            IDLE_CONNECTION_SECONDS > longestPollSleepSeconds,
            "a pooled connection idles out after ${IDLE_CONNECTION_SECONDS}s, before the next poll (up to ${longestPollSleepSeconds}s later): every poll would open a new TLS connection",
        )
    }

    @Test
    fun `the pool does not hold a connection past the shortest server-side close the vendors report`() {
        assertTrue(IDLE_CONNECTION_SECONDS < 90L, "Front Door is reported to close an idle client connection after 90 s")
    }

    @Test
    fun `the dispatcher threads outlive the pool idle time`() {
        assertTrue(
            DISPATCHER_THREAD_KEEP_ALIVE_SECONDS > IDLE_CONNECTION_SECONDS,
            "a dispatcher thread that dies before the connection it served is dropped is a new thread for every poll",
        )
    }

    @Test
    fun `a connection is not probed before OkHttp's own 10 s check`() {
        val connection =
            object : Connection {
                override fun handshake(): Handshake? = null

                override fun protocol(): Protocol = Protocol.HTTP_1_1

                override fun route(): Route = error("not used by the probe")

                override fun socket(): Socket =
                    object : Socket() {
                        override fun getInputStream(): java.io.InputStream = error("a connection idle for 5 s must not be read")
                    }
            }
        assertFalse(connection.probeFindsItClosed(0L, nowNanos = 5L * 1_000_000_000L))
        assertTrue(PROBE_AFTER_IDLE_NANOS >= 10L * 1_000_000_000L)
    }

    // gkrost/unidrive-cli#1082, review of #1116: the 10 s default leaves a connection idle between 50 ms and 10 s unchecked;
    // a provider whose server closes earlier (S3: reported 3 to 5 s) lowers the probe through the factory and covers it.
    @Test
    fun `a lowered probe time reads a connection idle 5 s where the default does not`() {
        val closed =
            object : Connection {
                override fun handshake(): Handshake? = null

                override fun protocol(): Protocol = Protocol.HTTP_1_1

                override fun route(): Route = error("not used by the probe")

                override fun socket(): Socket =
                    object : Socket() {
                        override fun getInputStream(): java.io.InputStream = throw java.net.SocketException("the peer closed")
                    }
            }
        assertFalse(closed.probeFindsItClosed(0L, nowNanos = 5L * 1_000_000_000L), "the default leaves a connection idle 5 s unread")
        assertTrue(closed.probeFindsItClosed(0L, nowNanos = 5L * 1_000_000_000L, probeAfterIdleNanos = 2L * 1_000_000_000L), "S3's 2 s probe reads it")
    }
}
