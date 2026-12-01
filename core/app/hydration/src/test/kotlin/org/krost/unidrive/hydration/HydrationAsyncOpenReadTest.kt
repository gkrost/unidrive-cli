package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
    private val drive = MemProvider()
    private val engine =
        SyncEngine(
            provider = drive,
            db = db,
            syncRoot = Files.createDirectories(base.resolve("root")),
            cacheRoot = base.resolve("cache"),
            cacheKey = "profile",
        )
    private val hydration = HydrationImpl(engine, db)
    private val pool = Executors.newFixedThreadPool(4)
    private val pushed = Channel<String>(Channel.UNLIMITED)
    private var scope = CoroutineScope(SupervisorJob() + pool.asCoroutineDispatcher())
    private var ipc = HydrationIpcHandler(hydration)

    // Starts [ipc] the way the daemon does, on [dispatcher]: the subscriber's lines go to [pushed], one collector feeds the fan-out.
    private fun wire(executor: Executor = pool) {
        scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        ipc.start(scope) { connectionId, line ->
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
        db.close()
        base.toFile().deleteRecursively()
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

    // The lines pushed to the subscriber up to and including the first completed of [handleId].
    private suspend fun linesUntilCompleted(handleId: String): List<JsonObject> {
        val seen = mutableListOf<JsonObject>()
        withTimeout(10_000) {
            while (true) {
                val line = Json.parseToJsonElement(pushed.receive()).jsonObject
                seen += line
                if (line.string("event") == "completed" && line.string("handle_id") == handleId) break
            }
        }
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
            withTimeout(10_000) {
                while (done.size < 2) {
                    val line = Json.parseToJsonElement(pushed.receive()).jsonObject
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
            assertTrue(lines.any { it.string("event") == "failed" && it.string("error") == completed.string("error") }, lines.toString())
            val sync = call("""{"verb":"hydration.open_read","handle_id":"h3","path":"/broken.txt"}""")
            assertEquals(sync.string("error"), completed.string("error"), "the synchronous reply's token")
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
            wire(held)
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
        const val WAIT_MS = 10_000L
        const val TEST_MS = 60_000L
    }
}
