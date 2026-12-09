package org.krost.unidrive.internxt

import io.socket.engineio.client.EngineIOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.krost.unidrive.RemoteChangeChannelStatus
import org.krost.unidrive.internxt.model.InternxtCredentials
import org.krost.unidrive.testing.TestScratch
import java.net.ConnectException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * gkrost/unidrive-cli#1300: the change channel's reading for `daemon.status` `notifications`. When the client
 * stopped itself for the process (an endpoint that cannot be the notifications server), the status says the
 * channel is off — changes arrive by the timed walk only — instead of staying silent. Read-only, no provider
 * call, nothing retried by it. One named test per invariant.
 */
class NotificationsChannelStatusTest {
    private class FakeSocket : NotificationsSocket {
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
        }

        override fun close() {
            closed = true
        }

        fun emit(
            event: String,
            vararg args: Any?,
        ) = listeners[event].orEmpty().toList().forEach { it(args.toList()) }
    }

    private fun newClient(socket: FakeSocket): NotificationsClient =
        NotificationsClient(
            notificationsUrl = "https://notifications.example.invalid",
            tokenSupplier = { "" },
            onRemoteChange = {},
            socketFactory = { _, _ -> socket },
            scheduler =
                object : NotificationsScheduler {
                    override fun execute(task: Runnable) = task.run()

                    override fun schedule(
                        delayMs: Long,
                        task: Runnable,
                    ) { }

                    override fun shutdown() { }
                },
        )

    /** The endpoint cannot be the notifications server: the TLS identity fails. Stops the client for the process. */
    private fun wrongHostError() = EngineIOException("websocket error", SSLPeerUnverifiedException("hostname in certificate didn't match"))

    @Test
    fun `a_client_that_stopped_for_the_endpoint_says_the_channel_is_off`() {
        val socket = FakeSocket()
        val client = newClient(socket)
        client.connect("token")
        socket.emit("connect_error", wrongHostError())

        assertEquals(RemoteChangeChannelStatus.State.OFF, client.channelStatus().state, "the status must say off, not stay silent: changes arrive by the timed walk only")
        assertTrue(socket.closed, "the client stopped for the process: the socket is closed")
    }

    @Test
    fun `a_connected_client_says_connected`() {
        val socket = FakeSocket()
        val client = newClient(socket)
        client.connect("token")
        socket.emit("connect")

        assertEquals(RemoteChangeChannelStatus.State.CONNECTED, client.channelStatus().state, "a running channel is not off")
    }

    @Test
    fun `a_temporary_connect_error_keeps_the_channel_connecting`() {
        val socket = FakeSocket()
        val client = newClient(socket)
        client.connect("token")
        socket.emit("connect_error", EngineIOException("websocket error", ConnectException("refused")))

        assertEquals(RemoteChangeChannelStatus.State.CONNECTING, client.channelStatus().state, "a transport failure is retried; the channel is not off")
        assertFalse(socket.closed, "the socket stays for socket.io's backoff")
    }

    @Test
    fun `a_dropped_live_channel_reads_connecting_until_the_next_event`() {
        val socket = FakeSocket()
        val client = newClient(socket)
        client.connect("token")
        socket.emit("connect")
        socket.emit("disconnect")

        assertEquals(RemoteChangeChannelStatus.State.CONNECTING, client.channelStatus().state, "a dropped live channel is in socket.io's back-off, not connected")
    }

    // ── the provider answers daemon.status behind the existing remoteChangeChannelStatus member ──

    private fun writeValidCredentials(dir: java.nio.file.Path) {
        val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
        val exp = System.currentTimeMillis() / 1000 + 10L * 24 * 3600
        val jwt =
            encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray()) + "." +
                encoder.encodeToString("""{"exp":$exp}""".toByteArray()) + ".fake-signature"
        val creds = InternxtCredentials(jwt = jwt, mnemonic = "m", rootFolderId = "root", email = "t@example.invalid")
        Files.writeString(dir.resolve("credentials.json"), Json.encodeToString(InternxtCredentials.serializer(), creds))
    }

    /** A provider whose notifications client runs over [socket]; the listener is registered before authenticate. */
    private fun providerOver(
        tmp: java.nio.file.Path,
        socket: FakeSocket,
    ): InternxtProvider {
        val provider = InternxtProvider(InternxtConfig(credentialProtector = null, tokenPath = tmp, notificationsUrl = "http://127.0.0.1:9", notificationsEnabled = true))
        provider.notificationsClientFactory = { tokenSupplier, onRemoteChange ->
            NotificationsClient(
                notificationsUrl = "https://notifications.example.invalid",
                tokenSupplier = tokenSupplier,
                onRemoteChange = onRemoteChange,
                socketFactory = { _, _ -> socket },
                scheduler =
                    object : NotificationsScheduler {
                        override fun execute(task: Runnable) = task.run()

                        override fun schedule(
                            delayMs: Long,
                            task: Runnable,
                        ) { }

                        override fun shutdown() { }
                    },
            )
        }
        return provider
    }

    private suspend fun withTmp(block: suspend (java.nio.file.Path) -> Unit) {
        val tmp = TestScratch.directory("internxt-chan-status-")
        try {
            writeValidCredentials(tmp)
            block(tmp)
        } finally {
            Files.walk(tmp).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `status_says_the_change_channel_is_off_after_the_client_stopped`() = runBlocking {
        withTmp { tmp ->
            val socket = FakeSocket()
            val provider = providerOver(tmp, socket)
            try {
                provider.onRemoteChangeHint { }
                provider.authenticate()
                socket.emit("connect_error", wrongHostError())

                assertEquals(
                    RemoteChangeChannelStatus.State.OFF,
                    provider.remoteChangeChannelStatus().state,
                    "daemon.status notifications says off: the endpoint stopped the client, the walk catches changes",
                )
            } finally {
                provider.close()
            }
        }
    }

    @Test
    fun `status_is_silent_while_the_change_channel_runs`() = runBlocking {
        withTmp { tmp ->
            val socket = FakeSocket()
            val provider = providerOver(tmp, socket)
            try {
                provider.onRemoteChangeHint { }
                provider.authenticate()
                socket.emit("connect")

                assertEquals(
                    RemoteChangeChannelStatus.State.CONNECTED,
                    provider.remoteChangeChannelStatus().state,
                    "nothing says off while the channel runs",
                )
            } finally {
                provider.close()
            }
        }
    }

    @Test
    fun `a_provider_whose_channel_never_started_says_off`() = runBlocking {
        withTmp { tmp ->
            val provider = InternxtProvider(InternxtConfig(credentialProtector = null, tokenPath = tmp, notificationsUrl = "http://127.0.0.1:9", notificationsEnabled = true))
            try {
                provider.authenticate()
                assertEquals(
                    RemoteChangeChannelStatus.State.OFF,
                    provider.remoteChangeChannelStatus().state,
                    "no listener (a one-shot command, or the switch off): the channel is off, not unsupported",
                )
            } finally {
                provider.close()
            }
        }
    }
}
