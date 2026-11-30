package org.krost.unidrive.sync

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.krost.unidrive.testing.TestScratch

class IpcProgressReporterTest {
    private lateinit var socketDir: Path
    private lateinit var socketPath: Path
    private var server: IpcServer? = null

    @BeforeTest
    fun setUp() {
        socketDir = TestScratch.directory("unidrive-ipc-reporter-test")
        socketPath = socketDir.resolve("test.sock")
    }

    @AfterTest
    fun tearDown() {
        server?.close()
        Files.deleteIfExists(socketPath)
        Files.deleteIfExists(socketDir)
    }

    private fun connectClient(): SocketChannel {
        val client = SocketChannel.open(StandardProtocolFamily.UNIX)
        client.connect(UnixDomainSocketAddress.of(socketPath))
        client.configureBlocking(false)
        return client
    }

    /**
     * UD-214: wait for the IpcServer's accept loop (on `Dispatchers.IO`) to
     * have registered at least [atLeast] clients. Replaces the
     * `delay(100)` "hope it's enough" pattern that flaked on slow CI
     * runners — `delay` advances virtual time under `runTest` while the
     * accept loop runs on a real thread. `Thread.sleep` here is the right
     * primitive: we genuinely need real wall-clock to elapse for the
     * accept thread to make progress.
     */
    private fun awaitClientCount(
        server: IpcServer,
        atLeast: Int = 1,
        timeoutMs: Long = 2000,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (server.clientCount < atLeast && System.currentTimeMillis() < deadline) {
            Thread.sleep(5)
        }
        check(server.clientCount >= atLeast) {
            "UD-214: server did not register $atLeast client(s) within ${timeoutMs}ms " +
                "(saw ${server.clientCount})"
        }
    }

    // UD-214 synchronization contract (kept here as a one-place reference):
    //   1. server.start(scope) — accept + broadcast loops launched on Dispatchers.IO.
    //   2. connectClient() — TCP connect blocks until server-side accept() returns.
    //   3. awaitClientCount(server, 1) — wait for the accept loop to register the
    //      newly-accepted client in the `clients` list. Without this gate, an emit
    //      that races accept() finds an empty client list and drops the message.
    //   4. emit*() — IpcProgressReporter puts the JSON line on the server's
    //      `Channel<String>`. The broadcast loop drains it on its next iteration
    //      and writes to every registered client.
    //   5. readLines(client, timeoutMs = N) — blocks until the bytes show up or
    //      the deadline expires. Owns its own wall-clock budget; never sees
    //      virtual time.
    // The previous `delay(100)` pattern was wrong because runTest's virtual
    // time doesn't advance the Dispatchers.IO accept loop's real-thread clock.

    private suspend fun readLines(
        client: SocketChannel,
        timeoutMs: Long = 2000,
        minLines: Int = 1,
    ): List<String> {
        val buf = ByteBuffer.allocate(8192)
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            buf.clear()
            val n = client.read(buf)
            if (n > 0) {
                buf.flip()
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                sb.append(String(bytes, Charsets.UTF_8))
                val lineCount = sb.count { it == '\n' }
                if (lineCount >= minLines) break
            }
            delay(50)
        }
        return sb.toString().lines().filter { it.isNotBlank() }
    }

    /**
     * Issue `sync.subscribe` on `client` and drain the {"ok":true} reply
     * line plus any subsequent state-dump lines. Production code registers
     * this verb in SyncCommand; tests must register it themselves on the
     * IpcServer they constructed. Idempotent across tests within a run.
     *
     * Returns after the post-reply state-dump has completed and the
     * connection is registered in IpcServer.syncSubscribers.
     */
    private suspend fun subscribeSync(client: SocketChannel) {
        runCatching {
            server!!.registerHandler("sync.subscribe") { connId, _ ->
                server!!.scheduleAfterReply(connId) {
                    server!!.flushStateDumpTo(connId)
                    server!!.registerSyncSubscriber(connId)
                }
                """{"ok":true}"""
            }
            server!!.registerConnectionCloseListener { connId ->
                server!!.unregisterSyncSubscriber(connId)
            }
        }
        val subscribedBefore = server!!.syncSubscribersSnapshot.size
        val req = """{"verb":"sync.subscribe"}""" + "\n"
        val w = ByteBuffer.wrap(req.toByteArray(Charsets.UTF_8))
        while (w.hasRemaining()) client.write(w)
        // The reply: waited for until it is there, however slow the runner is (readLines returns at the first line).
        readLines(client, timeoutMs = 30_000, minLines = 1)
        // The afterReply hook runs in the handlerDispatcher coroutine after the reply was written: it flushes the state
        // dump and then registers the subscriber, so a reader that has the reply may still be ahead of it. Wait for the
        // registration itself. Thread.sleep, not delay(): the server runs on real threads, runTest on virtual time.
        val deadline = System.currentTimeMillis() + 30_000
        while (server!!.syncSubscribersSnapshot.size <= subscribedBefore && System.currentTimeMillis() < deadline) Thread.sleep(5)
        check(server!!.syncSubscribersSnapshot.size > subscribedBefore) { "the connection never became a sync subscriber" }
        // The state dump was written before the registration: take whatever is in the socket now.
        readLines(client, timeoutMs = 100, minLines = Int.MAX_VALUE)
    }

    private fun parseJson(line: String): JsonObject = Json.decodeFromString(JsonObject.serializer(), line)

    @Test
    fun `onScanProgress emits scan_progress event`() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "personal")
            reporter.onScanProgress("remote", 42)

            val lines = readLines(client)
            val json = lines.map { parseJson(it) }.first { it["event"]!!.jsonPrimitive.content == "scan_progress" }
            assertEquals("scan_progress", json["event"]!!.jsonPrimitive.content)
            assertEquals("personal", json["profile"]!!.jsonPrimitive.content)
            assertEquals("remote", json["phase"]!!.jsonPrimitive.content)
            assertEquals("42", json["count"]!!.jsonPrimitive.content)
            assertNotNull(json["timestamp"])
            client.close()
        }

    @Test
    fun `onActionProgress emits action_progress event`() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "work")
            reporter.onActionProgress(3, 10, "DownloadFile", "/docs/report.pdf")

            val lines = readLines(client)
            val json = lines.map { parseJson(it) }.first { it["event"]!!.jsonPrimitive.content == "action_progress" }
            assertEquals("action_progress", json["event"]!!.jsonPrimitive.content)
            assertEquals("3", json["index"]!!.jsonPrimitive.content)
            assertEquals("10", json["total"]!!.jsonPrimitive.content)
            assertEquals("DownloadFile", json["action"]!!.jsonPrimitive.content)
            assertEquals("/docs/report.pdf", json["path"]!!.jsonPrimitive.content)
            client.close()
        }

    // UD-214: re-enabled. Was @Ignore'd ("Flaky IPC race; see archive#108") because
    // the delay(200)/yield() pattern couldn't reliably wait for the
    // Dispatchers.IO accept loop under runTest's virtual time.
    @Test
    fun `onSyncComplete emits sync_complete event`() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "personal")
            reporter.onSyncComplete(downloaded = 5, uploaded = 3, conflicts = 1, durationMs = 12345)

            val lines = readLines(client, timeoutMs = 5000, minLines = 1)
            val syncCompleteLines =
                lines.filter {
                    try {
                        parseJson(it)["event"]?.jsonPrimitive?.content == "sync_complete"
                    } catch (_: Exception) {
                        false
                    }
                }
            assertTrue(syncCompleteLines.isNotEmpty(), "Expected sync_complete event but got: $lines")
            val json = parseJson(syncCompleteLines.first())
            assertEquals("sync_complete", json["event"]!!.jsonPrimitive.content)
            assertEquals("5", json["downloaded"]!!.jsonPrimitive.content)
            assertEquals("3", json["uploaded"]!!.jsonPrimitive.content)
            assertEquals("1", json["conflicts"]!!.jsonPrimitive.content)
            assertEquals("12345", json["duration_ms"]!!.jsonPrimitive.content)
            client.close()
        }

    // UD-214: re-enabled. Was @Ignore'd on the same race class as
    // `onSyncComplete emits sync_complete event` above.
    @Test
    fun `emitSyncError sanitizes newlines`() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "personal")
            reporter.emitSyncError("line1\nline2\nline3")

            val lines = readLines(client)
            val errorLines = lines.filter { parseJson(it)["event"]!!.jsonPrimitive.content == "sync_error" }
            assertEquals(1, errorLines.size, "Error should be a single JSON line")
            val json = parseJson(errorLines.first())
            assertEquals("sync_error", json["event"]!!.jsonPrimitive.content)
            val message = json["message"]!!.jsonPrimitive.content
            assertFalse(message.contains("\n"), "Message should not contain raw newlines")
            assertEquals("line1 line2 line3", message)
            client.close()
        }

    // archive#1060: a provider exception can quote a pre-authenticated URL; IPC clients get host and path, not the query.
    @Test
    fun `warnings and sync errors carry no URL query`() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "personal")
            val text = "Request timeout has expired [url=https://x/y?tempauth=SECRET, request_timeout=600000 ms]"
            reporter.onWarning("Failed: /a.txt - $text")
            reporter.emitSyncError(text)

            val lines = readLines(client, minLines = 2)
            val messages =
                lines
                    .map { parseJson(it) }
                    .filter { it["event"]!!.jsonPrimitive.content in setOf("warning", "sync_error") }
                    .map { it["message"]!!.jsonPrimitive.content }
            assertEquals(2, messages.size, lines.toString())
            messages.forEach { assertFalse("SECRET" in it, it) }
            assertEquals("Failed: /a.txt - Request timeout has expired [url=https://x/y?<redacted>, request_timeout=600000 ms]", messages[0])
            assertEquals("Request timeout has expired [url=https://x/y?<redacted>, request_timeout=600000 ms]", messages[1])
            client.close()
        }

    @Test
    fun `emitSyncStarted emits sync_started event`() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "myprofile")
            reporter.emitSyncStarted()

            val lines = readLines(client)
            val json = lines.map { parseJson(it) }.first { it["event"]!!.jsonPrimitive.content == "sync_started" }
            assertEquals("sync_started", json["event"]!!.jsonPrimitive.content)
            assertEquals("myprofile", json["profile"]!!.jsonPrimitive.content)
            client.close()
        }

    @Test
    fun `all methods update server syncState`() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)
            // No client connected — this test exercises the in-process state
            // mutation path, not the IPC broadcast, so no awaitClientCount needed.

            val reporter = IpcProgressReporter(server!!, "testprofile")

            reporter.emitSyncStarted()
            var state = server!!.syncState
            assertNotNull(state)
            assertEquals("testprofile", state.profile)
            assertFalse(state.isComplete)

            reporter.onScanProgress("local", 10)
            state = server!!.syncState!!
            assertEquals("local", state.phase)
            assertEquals(10, state.scanCount)

            reporter.onActionCount(25)
            state = server!!.syncState!!
            assertEquals(25, state.actionTotal)

            reporter.onActionProgress(5, 25, "UploadFile", "/photos/cat.jpg")
            state = server!!.syncState!!
            assertEquals(5, state.actionIndex)
            assertEquals(25, state.actionTotal)
            assertEquals("UploadFile", state.lastAction)
            assertEquals("/photos/cat.jpg", state.lastPath)

            reporter.onSyncComplete(downloaded = 8, uploaded = 12, conflicts = 2, durationMs = 5000)
            state = server!!.syncState!!
            assertTrue(state.isComplete)
            assertEquals(8, state.downloaded)
            assertEquals(12, state.uploaded)
            assertEquals(2, state.conflicts)
            assertEquals(5000, state.durationMs)
        }

    // gkrost/unidrive-cli#267: a tripped safeguard is the same `warning` event with the same message as before, plus a stable
    // token and the trip's numbers, so a client tells it from any other warning without reading the English.
    @Test
    fun a_safeguard_warning_carries_the_stable_token_and_its_numbers() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "personal")
            val subtree = SafeguardTripped(SafeguardTripped.Kind.DELETE_SUBTREE, 19, 20, 80, "/Documents", "/home/u/OneDrive")
            val absolute = SafeguardTripped(SafeguardTripped.Kind.DELETE_ABSOLUTE, 99, null, 50, null, "/home/u/OneDrive")
            reporter.onSafeguard(subtree, deferred = true)
            reporter.onSafeguard(absolute, deferred = false)

            val events = readLines(client, minLines = 2).map { parseJson(it) }.filter { it["event"]!!.jsonPrimitive.content == "warning" }
            assertEquals(2, events.size, events.toString())
            events.forEach { assertEquals("safeguard_tripped", it["token"]!!.jsonPrimitive.content) }
            assertEquals(SafeguardText.warning(subtree, deferred = true), events[0]["message"]!!.jsonPrimitive.content)
            assertEquals(
                """{"kind":"max_delete_per_subtree_percent","planned":19,"total":20,"threshold":80,"subtree":"/Documents","deferred":true}""",
                events[0]["safeguard"].toString(),
            )
            assertEquals(
                """{"kind":"max_delete_absolute","planned":99,"threshold":50,"deferred":false}""",
                events[1]["safeguard"].toString(),
            )
            client.close()
        }

    @Test
    fun a_plain_warning_carries_no_safeguard_token() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            IpcProgressReporter(server!!, "personal").onWarning("Failed: /a.txt")

            val event = readLines(client, minLines = 1).map { parseJson(it) }.single { it["event"]!!.jsonPrimitive.content == "warning" }
            assertEquals(setOf("event", "profile", "message", "timestamp"), event.keys)
            client.close()
        }

    // gkrost/unidrive-cli#267: onSafeguard builds its own `warning` message instead of going through onWarning, so it must
    // keep onWarning's sanitising: redacted, one line, at most 500 characters. A sync_root is any local path.
    @Test
    fun a_safeguard_warning_message_is_redacted_single_line_and_capped() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val root = "/home/u/token=SECRET\nnext" + "/deep".repeat(120)
            val trip = SafeguardTripped(SafeguardTripped.Kind.DELETE_ABSOLUTE, 99, null, 50, null, root)
            IpcProgressReporter(server!!, "personal").onSafeguard(trip, deferred = true)

            val event = readLines(client, minLines = 1).map { parseJson(it) }.single { it["event"]!!.jsonPrimitive.content == "warning" }
            val message = event["message"]!!.jsonPrimitive.content
            assertFalse("SECRET" in message, message)
            assertFalse("\n" in message, message)
            assertEquals(500, message.length, message)
            assertTrue(
                message.startsWith(
                    "UD-265 Deletion safeguard: 99 deletes planned, exceeding max_delete_absolute=50. " +
                        "sync_root='/home/u/token=<redacted> next/deep",
                ),
                message,
            )
            client.close()
        }

    // gkrost/unidrive-cli#267: the remote-shrink and empty-sync_root guards are `warning` events with their own stable token
    // and numbers; the message is the engine's neutral text, with no CLI flag in it.
    @Test
    fun the_remote_shrink_and_empty_sync_root_warnings_carry_their_stable_tokens() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "personal")
            reporter.onSafeguard(org.krost.unidrive.engine.RemoteShrinkTripped(17, 5917, 50))
            reporter.onSafeguard(EmptySyncRootTripped("/home/u/OneDrive", 149, 205))

            val events = readLines(client, minLines = 2).map { parseJson(it) }.filter { it["event"]!!.jsonPrimitive.content == "warning" }
            assertEquals(listOf("remote_shrink_tripped", "empty_sync_root_tripped"), events.map { it["token"]!!.jsonPrimitive.content })
            assertEquals("""{"observed_alive":17,"baseline":5917,"min_percent":50}""", events[0]["guard"].toString())
            assertEquals("""{"hydrated":149,"total":205}""", events[1]["guard"].toString())
            events.forEach { assertFalse("--" in it["message"]!!.jsonPrimitive.content, it.toString()) }
            client.close()
        }

    @Test
    fun the_sync_root_changed_and_scope_warnings_carry_their_stable_tokens() =
        runTest {
            server = IpcServer(socketPath)
            server!!.start(backgroundScope)

            val client = connectClient()
            awaitClientCount(server!!)
            subscribeSync(client)

            val reporter = IpcProgressReporter(server!!, "personal")
            reporter.onSafeguard(SyncRootChangedTripped("/home/u/Old", "/home/u/OneDrive"))
            reporter.onSafeguard(ScopeGuardTripped(listOf("/Documents", "/Photos")))

            val events = readLines(client, minLines = 2).map { parseJson(it) }.filter { it["event"]!!.jsonPrimitive.content == "warning" }
            assertEquals(listOf("sync_root_changed_tripped", "scope_guard_tripped"), events.map { it["token"]!!.jsonPrimitive.content })
            assertEquals("""{"stored_root":"/home/u/Old","current_root":"/home/u/OneDrive"}""", events[0]["guard"].toString())
            assertEquals("""{"persisted_scope":["/Documents","/Photos"]}""", events[1]["guard"].toString())
            events.forEach { assertFalse("--" in it["message"]!!.jsonPrimitive.content, it.toString()) }
            client.close()
        }
}
