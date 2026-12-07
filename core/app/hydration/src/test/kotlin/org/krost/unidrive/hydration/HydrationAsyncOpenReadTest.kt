package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#445 item 7: `hydration.open_read` with `"async":true` answers `queued` at once, and the handle's one
 * `completed` event (direction download) carries what the synchronous reply carries, or the failure token. The daemon's wiring is
 * reproduced: the hydration layer's events reach [HydrationIpcHandler.dispatchEvent] through one collector, a subscriber's lines
 * are what it is pushed. If the async branch is switched off, the request waits for the bytes and the first test times out; if
 * the interception is switched off, the engine's own completed (no cache_path) reaches the subscriber first.
 */
class HydrationAsyncOpenReadTest {
    private val base: Path = TestScratch.directory("ud-async-open-read")
    private val db = StateDatabase(base.resolve("state.db")).also { it.initialize() }
    private val uploads = TestUploadScope()
    private val drive = MemProvider()
    private val engine =
        SyncEngine(
            provider = drive,
            db = db,
            syncRoot = Files.createDirectories(base.resolve("root")),
            cacheRoot = base.resolve("cache"),
            cacheKey = "profile",
        )
    private val hydration = HydrationImpl(engine, db, recoveryUploadScope = uploads.scope)
    private val pool = Executors.newFixedThreadPool(4)
    private val pushed = Channel<String>(Channel.UNLIMITED)
    private var scope = CoroutineScope(SupervisorJob() + pool.asCoroutineDispatcher())
    private var ipc = HydrationIpcHandler(hydration)

    // Lines read from [pushed] while checking that no further completed came, kept for the next read.
    private val backlog = ArrayDeque<JsonObject>()

    // Starts [ipc] the way the daemon does, on [dispatcher]: the subscriber's lines go to [pushed] (the writer, behind the real
    // subscriber queue, parks on [writerGate] while it is set), one collector feeds the fan-out.
    private fun wire(
        dispatcher: CoroutineDispatcher = pool.asCoroutineDispatcher(),
        writerGate: CompletableDeferred<Unit>? = null,
    ) {
        scope = CoroutineScope(SupervisorJob() + dispatcher)
        ipc.start(scope) { connectionId, line ->
            writerGate?.await()
            if (connectionId == SUBSCRIBER) pushed.trySend(line)
            true
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { hydration.events.collect { ipc.dispatchEvent(it) } }
    }

    @AfterTest
    fun close() {
        drive.downloadRelease?.complete(Unit)
        scope.cancel()
        pool.shutdownNow()
        try {
            uploads.drain()
        } finally {
            db.close()
            base.toFile().deleteRecursively()
        }
    }

    private suspend fun scan() = MountEngine.over(engine).enumerateRemoteIntoState(false)

    private suspend fun call(
        request: String,
        connectionId: String = CLIENT,
    ): JsonObject = Json.parseToJsonElement(withTimeout(WAIT_MS) { ipc.handle(connectionId, request) }).jsonObject

    // Every test is bounded: a wait that never ends fails the test instead of holding the build.
    private fun bounded(body: suspend CoroutineScope.() -> Unit) = runBlocking<Unit> { withTimeout(TEST_MS) { body() } }

    private suspend fun subscribe() = assertTrue(call("""{"verb":"hydration.subscribe"}""", SUBSCRIBER).bool("ok"))

    private fun asyncRead(handleId: String, path: String) = """{"verb":"hydration.open_read","handle_id":"$handleId","path":"$path","async":true}"""

    private suspend fun nextLine(): JsonObject = backlog.removeFirstOrNull() ?: Json.parseToJsonElement(pushed.receive()).jsonObject

    private fun JsonObject.isCompletedOf(handleId: String) = string("event") == "completed" && string("handle_id") == handleId

    // The lines pushed to the subscriber up to and including the first completed of [handleId]; then, for [QUIET_MS], no
    // other completed of that handle may follow (the lines that do come are kept for the next read).
    private suspend fun linesUntilCompleted(handleId: String): List<JsonObject> {
        val seen = mutableListOf<JsonObject>()
        withTimeout(WAIT_MS) {
            while (true) {
                val line = nextLine()
                seen += line
                if (line.isCompletedOf(handleId)) break
            }
        }
        val after = mutableListOf<JsonObject>()
        withTimeoutOrNull(QUIET_MS) { while (true) after += Json.parseToJsonElement(pushed.receive()).jsonObject }
        assertTrue(after.none { it.isCompletedOf(handleId) }, "exactly one completed of $handleId, then: $after")
        backlog.addAll(after)
        return seen
    }

    private suspend fun completedOf(handleId: String): JsonObject = linesUntilCompleted(handleId).last()

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.content

    private fun JsonObject.bool(key: String): Boolean = this[key]?.jsonPrimitive?.content == "true"

    private fun seedWithContentId(path: String, bytes: String) {
        drive.seed(path, bytes.toByteArray())
        drive.items[path] = drive.items.getValue(path).copy(contentId = "obj-$path|${bytes.length}")
        // The download names the bytes it wrote, as a provider that names its items' bytes does.
        drive.receiptFor = { remotePath, staged ->
            org.krost.unidrive.DownloadReceipt(Files.size(staged), contentId = drive.items.getValue(remotePath).contentId)
        }
    }

    private fun stallDownloads(): Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>> {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        drive.downloadReached = reached
        drive.downloadRelease = release
        return reached to release
    }

    @Test
    fun `async open_read answers queued at once and the completed event carries what the reply would`() =
        bounded {
            wire()
            seedWithContentId("/a.txt", "hello")
            scan()
            subscribe()
            val (reached, release) = stallDownloads()

            val reply = withTimeout(5_000) { call(asyncRead("h1", "/a.txt")) }

            assertEquals(Json.parseToJsonElement("""{"ok":true,"queued":true,"handle_id":"h1","path":"/a.txt"}"""), reply)
            withTimeout(5_000) { reached.await() }
            release.complete(Unit)
            val lines = linesUntilCompleted("h1")
            assertEquals(1, lines.count { it.string("event") == "completed" }, "one completed for the read: $lines")
            val completed = lines.last()
            assertEquals("download", completed.string("direction"))
            assertTrue(completed.bool("ok"), completed.toString())
            assertEquals("hello", Files.readString(Path.of(completed.string("cache_path")!!)), "cache_path names the bytes: $completed")
            assertEquals("obj-/a.txt|5", completed.string("content_id"), completed.toString())
            assertEquals("5", completed.string("size"), completed.toString())
            // The synchronous reply of the same (now warm) file carries the same members.
            val sync = call("""{"verb":"hydration.open_read","handle_id":"h2","path":"/a.txt"}""")
            for (key in listOf("cache_path", "content_id", "etag", "size")) assertEquals(sync.string(key), completed.string(key), key)
            assertTrue(hydration.holdsHandles(CLIENT), "the handle is the connection's, as a synchronous read's")
            val status = call("""{"verb":"hydration.handle_status","handle_id":"h1"}""")
            assertEquals(completed.string("cache_path"), (status.getValue("completed") as JsonObject).string("cache_path"), "handle_status answers it")
        }

    @Test
    fun `one connection carries several async reads that wait at once`() =
        bounded {
            wire()
            seedWithContentId("/a.txt", "hello")
            seedWithContentId("/b.txt", "world")
            scan()
            subscribe()
            val (reached, release) = stallDownloads()

            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))
            withTimeout(5_000) { reached.await() }
            assertTrue(withTimeout(5_000) { call(asyncRead("h2", "/b.txt")) }.bool("queued"), "a second read on the same connection")
            assertEquals("busy", call(asyncRead("h1", "/b.txt")).string("error"), "a handle id that is pending already")
            release.complete(Unit)

            val done = mutableMapOf<String, JsonObject>()
            withTimeout(WAIT_MS) {
                while (done.size < 2) {
                    val line = nextLine()
                    if (line.string("event") == "completed") done[line.string("handle_id")!!] = line
                }
            }
            assertEquals("hello", Files.readString(Path.of(done.getValue("h1").string("cache_path")!!)))
            assertEquals("world", Files.readString(Path.of(done.getValue("h2").string("cache_path")!!)))
        }

    @Test
    fun `a failed async read ends with completed ok false and the token the synchronous reply carries`() =
        bounded {
            wire()
            drive.seed("/broken.txt", "hello".toByteArray())
            scan()
            subscribe()

            // Refused before any download: no event of the engine's own, the completed is the only line.
            assertTrue(call(asyncRead("h1", "/missing.txt")).bool("queued"))
            val missing = completedOf("h1")
            assertFalse(missing.bool("ok"))
            assertEquals(HydrationError.UNKNOWN_PATH_TOKEN, missing.string("error"), missing.toString())
            assertNull(missing["cache_path"])

            // A download that fails: `failed` first, as for a synchronous read, then one completed with the same token.
            drive.downloadAttempt = { _, _ -> throw java.io.IOException("connection reset") }
            assertTrue(call(asyncRead("h2", "/broken.txt")).bool("queued"))
            val lines = linesUntilCompleted("h2")
            val completed = lines.last()
            assertFalse(completed.bool("ok"))
            assertEquals(1, lines.count { it.string("event") == "completed" }, lines.toString())
            // The failed event and the synchronous reply answer provider_error (level 31); its message is the
            // text the completed event still carries in error (the completed event is I2's to convert).
            assertTrue(
                lines.any {
                    it.string("event") == "failed" && it.string("error") == "provider_error" && it.string("message") == completed.string("error")
                },
                lines.toString(),
            )
            val sync = call("""{"verb":"hydration.open_read","handle_id":"h3","path":"/broken.txt"}""")
            assertEquals("provider_error", sync.string("error"), "the synchronous reply's generic token")
            assertEquals(completed.string("error"), sync.string("message"), "the synchronous reply's redacted text")
        }

    @Test
    fun `a cancel ends an async read that waits for its download, and the download stops`() =
        bounded {
            wire()
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            subscribe()
            val (reached, _) = stallDownloads()
            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))
            withTimeout(5_000) { reached.await() }

            val reply = call("""{"verb":"hydration.cancel","path":"/a.txt","handle_id":"h1"}""")

            assertTrue(reply.bool("cancelled"), reply.toString())
            val completed = completedOf("h1")
            assertFalse(completed.bool("ok"))
            assertEquals(HydrationError.CANCELLED_TOKEN, completed.string("error"))
            assertFalse(Files.exists(engine.resolveCachePath("/a.txt")), "no copy is left")
            assertFalse(hydration.holdsHandles(CLIENT), "no handle is left")
            assertFalse(call("""{"verb":"hydration.cancel","path":"/a.txt","handle_id":"h1"}""").bool("cancelled"), "idempotent")
        }

    @Test
    fun `a cancel that comes before the read reaches its download ends it without one`() =
        bounded {
            val held = HeldExecutor(pool)
            wire(held.asCoroutineDispatcher())
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            subscribe()
            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))

            assertTrue(call("""{"verb":"hydration.cancel","path":"/a.txt","handle_id":"h1"}""").bool("cancelled"))
            held.release()

            assertEquals(HydrationError.CANCELLED_TOKEN, completedOf("h1").string("error"))
            assertTrue(drive.downloads.isEmpty(), "nothing was downloaded: ${drive.downloads}")
            assertFalse(hydration.holdsHandles(CLIENT))
        }

    @Test
    fun `close_read of a pending async read cancels it`() =
        bounded {
            wire()
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            subscribe()
            val (reached, _) = stallDownloads()
            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))
            withTimeout(5_000) { reached.await() }

            assertTrue(call("""{"verb":"hydration.close_read","handle_id":"h1"}""").bool("ok"))

            assertEquals(HydrationError.CANCELLED_TOKEN, completedOf("h1").string("error"))
            assertFalse(hydration.holdsHandles(CLIENT))
        }

    @Test
    fun `a connection that closes ends its pending async read as it ends a synchronous read's wait`() =
        bounded {
            wire()
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            subscribe()
            val (reached, _) = stallDownloads()
            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))
            withTimeout(5_000) { reached.await() }
            assertTrue(ipc.holdsConnectionState(CLIENT), "a pending read holds its connection open while idle")

            // The daemon's two close listeners.
            hydration.onConnectionClosed(CLIENT)
            ipc.onSubscriberDisconnect(CLIENT)

            assertEquals(HydrationError.CANCELLED_TOKEN, completedOf("h1").string("error"))
            assertFalse(hydration.holdsHandles(CLIENT))
            assertFalse(Files.exists(engine.resolveCachePath("/a.txt")), "the download nobody waits for stopped")
        }

    @Test
    fun `a synchronous open_read is unchanged, and its completed carries no cache_path`() =
        bounded {
            wire()
            seedWithContentId("/a.txt", "hello")
            scan()
            subscribe()

            val reply = call("""{"verb":"hydration.open_read","handle_id":"h1","path":"/a.txt"}""")

            assertTrue(reply.bool("ok"))
            assertNull(reply["queued"])
            assertEquals("hello", Files.readString(Path.of(reply.string("cache_path")!!)))
            val completed = completedOf("h1")
            assertEquals(setOf("event", "seq", "path", "handle_id", "direction", "ok"), completed.keys, completed.toString())
        }

    // Review finding 1: a cancel that lands while the read's body already runs and before anything else could publish its job.
    // The dispatcher is Unconfined, so the body runs inside the request, before `launch` returns; the cancel is sent from the
    // read's own entry into openForRead. It must stop the read: the download stays stalled and is never released here.
    @Test
    fun `a cancel that lands while the read starts is not lost`() =
        bounded {
            val cancels = mutableListOf<JsonObject>()
            val hooked =
                object : Hydration by hydration {
                    override suspend fun openForRead(connectionId: String, handleId: String, path: String): OpenResult {
                        cancels += Json.parseToJsonElement(ipc.handle(CLIENT, """{"verb":"hydration.cancel","path":"$path","handle_id":"$handleId"}""")).jsonObject
                        return hydration.openForRead(connectionId, handleId, path)
                    }
                }
            ipc = HydrationIpcHandler(hooked)
            wire(Dispatchers.Unconfined)
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            subscribe()
            stallDownloads()

            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))

            assertTrue(cancels.single().bool("cancelled"), "the cancel found the read: $cancels")
            assertEquals(HydrationError.CANCELLED_TOKEN, completedOf("h1").string("error"), "ended without the stalled download")
            assertFalse(Files.exists(engine.resolveCachePath("/a.txt")), "no copy is left")
            assertFalse(hydration.holdsHandles(CLIENT))
        }

    // Review finding 2: a read is known by its connection and its handle id. Another connection's read under the same id, sync
    // or async, is neither refused nor held back.
    @Test
    fun `another connection's read under the same handle id is untouched`() =
        bounded {
            wire()
            seedWithContentId("/a.txt", "hello")
            seedWithContentId("/b.txt", "world")
            scan()
            subscribe()
            assertTrue(call("""{"verb":"hydration.open_read","handle_id":"warm","path":"/b.txt"}""").bool("ok"))
            linesUntilCompleted("warm")
            val (reached, release) = stallDownloads()
            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))
            withTimeout(WAIT_MS) { reached.await() }

            val sync = call("""{"verb":"hydration.open_read","handle_id":"h1","path":"/b.txt"}""", OTHER)
            assertTrue(sync.bool("ok"), sync.toString())
            val otherCompleted = completedOf("h1")
            assertEquals("/b.txt", otherCompleted.string("path"), "the other connection's completed reaches the subscriber: $otherCompleted")
            assertNull(otherCompleted["cache_path"], "it is a synchronous read's")
            assertTrue(call(asyncRead("h1", "/b.txt"), OTHER).bool("queued"), "the same id on another connection is not busy")
            val otherAsync = completedOf("h1")
            assertEquals("/b.txt", otherAsync.string("path"))
            assertEquals("world", Files.readString(Path.of(otherAsync.string("cache_path")!!)))

            release.complete(Unit)
            val mine = completedOf("h1")
            assertEquals("/a.txt", mine.string("path"))
            assertEquals("hello", Files.readString(Path.of(mine.string("cache_path")!!)))
        }

    // Review finding 4: the outcome never reaches the fan-out (the collector is gone). It is handed out directly after the
    // delivery bound, and the read is forgotten: the handle id is free again and the connection no longer held by it.
    @Test
    fun `an outcome the collector never delivers is handed out and the read forgotten`() =
        bounded {
            val lostInOrder =
                object : Hydration by hydration {
                    override suspend fun emitInOrder(event: HydrationEvent): Boolean = true // accepted, never collected
                }
            ipc = HydrationIpcHandler(lostInOrder, asyncDeliveryTimeoutMs = 300)
            wire()
            seedWithContentId("/a.txt", "hello")
            scan()
            subscribe()

            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))

            val completed = completedOf("h1")
            assertEquals("hello", Files.readString(Path.of(completed.string("cache_path")!!)), completed.toString())
            assertTrue(call("""{"verb":"hydration.close_read","handle_id":"h1"}""").bool("ok"))
            assertFalse(ipc.holdsConnectionState(CLIENT), "nothing holds the connection any more")
            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"), "the handle id is free again")
        }

    // Review point on the early subscriber: its writer is stuck while far more progress than its queue holds comes in; the
    // async read's completed is still delivered (drop-oldest never drops an outcome), behind a `lost`.
    @Test
    fun `the completed of an async read survives a full subscriber queue`() =
        bounded {
            val gate = CompletableDeferred<Unit>()
            wire(writerGate = gate)
            seedWithContentId("/a.txt", "hello")
            scan()
            subscribe()
            ipc.dispatchEvent(HydrationEvent.Hydrating("/p0")) // taken by the writer, which parks on the gate
            repeat(HydrationIpcHandler.SUBSCRIBER_QUEUE_CAPACITY * 3) { ipc.dispatchEvent(HydrationEvent.Downloading("/p$it", "x$it", it.toLong(), 0L)) }

            assertTrue(call(asyncRead("h1", "/a.txt")).bool("queued"))
            kotlinx.coroutines.delay(QUIET_MS) // the read ends while the writer is still stuck
            gate.complete(Unit)

            val lines = linesUntilCompleted("h1")
            assertTrue(lines.any { it.string("event") == "lost" }, "progress was dropped: ${lines.size} lines")
            assertEquals("hello", Files.readString(Path.of(lines.last().string("cache_path")!!)))
        }

    @Test
    fun `an async member that is not a boolean is refused, not read synchronously`() =
        bounded {
            wire()
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            for (value in listOf("1", "null", "\"yes\"")) {
                val reply = call("""{"verb":"hydration.open_read","handle_id":"h1","path":"/a.txt","async":$value}""")
                assertEquals("invalid_async", reply.string("error"), "async:$value -> $reply")
            }
            assertTrue(drive.downloads.isEmpty(), "nothing was read")
        }

    @Test
    fun `a handler that was never started refuses an async read`() =
        bounded {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            assertEquals("unsupported", call(asyncRead("h1", "/a.txt")).string("error"))
            withTimeoutOrNull(200) { pushed.receive() }.let { assertNull(it) }
        }

    // An executor that queues every task until [release]: the async read is queued but has not run.
    private class HeldExecutor(private val delegate: Executor) : Executor {
        private val queue = ArrayList<Runnable>()
        private var held = true

        override fun execute(command: Runnable) {
            synchronized(this) {
                if (held) {
                    queue += command
                    return
                }
            }
            delegate.execute(command)
        }

        fun release() {
            val tasks = synchronized(this) { held = false; queue.toList().also { queue.clear() } }
            tasks.forEach(delegate::execute)
        }
    }

    private companion object {
        const val CLIENT = "client"
        const val SUBSCRIBER = "subscriber"
        const val OTHER = "other-client"
        const val WAIT_MS = 10_000L
        const val TEST_MS = 60_000L
        const val QUIET_MS = 500L
    }
}
