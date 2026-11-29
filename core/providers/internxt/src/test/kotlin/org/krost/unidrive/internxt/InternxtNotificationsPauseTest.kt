package org.krost.unidrive.internxt

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.krost.unidrive.internxt.model.InternxtCredentials
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1083: a paused daemon keeps no notifications socket (it reconnected every 60 s for nothing),
 * and resume reopens it. One named test per invariant.
 */
class InternxtNotificationsPauseTest {
    private class RecordingSocket : NotificationsSocket {
        var connectCalls = 0
        var closed = false

        override fun on(
            event: String,
            listener: (List<Any?>) -> Unit,
        ) {}

        override fun connect() {
            connectCalls++
        }

        override fun close() {
            closed = true
        }
    }

    private fun withProvider(block: suspend (InternxtProvider, MutableList<RecordingSocket>) -> Unit) {
        val tmp: Path = TestScratch.directory("internxt-notif-pause-")
        try {
            val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
            val exp = System.currentTimeMillis() / 1000 + 10L * 24 * 3600
            val jwt =
                encoder.encodeToString("""{"alg":"HS256","typ":"JWT"}""".toByteArray()) + "." +
                    encoder.encodeToString("""{"exp":$exp}""".toByteArray()) + ".fake-signature"
            val creds = InternxtCredentials(jwt = jwt, mnemonic = "m", rootFolderId = "root", email = "t@example.invalid")
            Files.writeString(tmp.resolve("credentials.json"), Json.encodeToString(InternxtCredentials.serializer(), creds))
            val sockets = mutableListOf<RecordingSocket>()
            val provider = InternxtProvider(InternxtConfig(credentialProtector = null, tokenPath = tmp, notificationsUrl = "http://127.0.0.1:9", notificationsEnabled = true))
            provider.notificationsClientFactory = { supplier, onChange ->
                NotificationsClient(
                    notificationsUrl = "http://127.0.0.1:9",
                    tokenSupplier = supplier,
                    onRemoteChange = onChange,
                    socketFactory = { _, _ -> RecordingSocket().also { sockets += it } },
                )
            }
            try {
                runBlocking { block(provider, sockets) }
            } finally {
                provider.close()
            }
        } finally {
            Files.walk(tmp).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `pausing closes the socket and drops the client`() =
        withProvider { provider, sockets ->
            provider.onRemoteChangeHint { }
            provider.authenticate()
            assertEquals(1, sockets.size)

            provider.onRemoteChangePaused(true)

            assertTrue(sockets.single().closed, "the socket is closed, so socket.io makes no more attempts")
            assertNull(provider.notificationsClient)
        }

    @Test
    fun `while paused authenticate and a new listener open no socket`() =
        withProvider { provider, sockets ->
            provider.onRemoteChangePaused(true)

            provider.authenticate()
            provider.onRemoteChangeHint { }
            provider.reloadCredentials()

            assertEquals(0, sockets.size, "no connection attempt while paused")
            assertNull(provider.notificationsClient)
        }

    @Test
    fun `resuming reopens the socket`() =
        withProvider { provider, sockets ->
            provider.onRemoteChangeHint { }
            provider.authenticate()
            provider.onRemoteChangePaused(true)

            provider.onRemoteChangePaused(false)

            assertEquals(2, sockets.size)
            assertEquals(1, sockets.last().connectCalls)
            assertNotNull(provider.notificationsClient)
        }

    @Test
    fun `resuming opens no socket for a process that listens for no hints`() =
        withProvider { provider, sockets ->
            provider.authenticate()
            provider.onRemoteChangePaused(true)

            provider.onRemoteChangePaused(false)

            assertEquals(0, sockets.size)
        }
}
