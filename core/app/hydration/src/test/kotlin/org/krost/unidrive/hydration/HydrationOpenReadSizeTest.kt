package org.krost.unidrive.hydration

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#445 (item 15): the `hydration.open_read` ok reply carries `size`, the length of the file at `cache_path`
 * as served, beside `etag`. It is read from the file, so it is the length of what the client reads, whatever the row says.
 */
class HydrationOpenReadSizeTest {
    private val base: Path = TestScratch.directory("ud-open-read-size")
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
    private val ipc = HydrationIpcHandler(hydration)

    @AfterTest
    fun close() {
        try {
            uploads.drain()
        } finally {
            db.close()
            base.toFile().deleteRecursively()
        }
    }

    private suspend fun scan() = MountEngine.over(engine).enumerateRemoteIntoState(false)

    private suspend fun call(request: String): JsonObject = Json.parseToJsonElement(ipc.handle("client", request)).jsonObject

    private suspend fun openRead(path: String): JsonObject =
        call("""{"verb":"hydration.open_read","handle_id":"r-$path","path":"$path"}""").also { assertOk(it) }

    private fun assertOk(reply: JsonObject) = assertEquals("true", reply.getValue("ok").jsonPrimitive.content, reply.toString())

    private fun JsonObject.size(): Long? = this["size"]?.jsonPrimitive?.content?.toLong()

    private fun replaceInCloud(
        path: String,
        bytes: ByteArray,
        token: String,
    ) {
        drive.remote[path] = bytes
        val prior = drive.items.getValue(path)
        drive.items[path] = prior.copy(size = bytes.size.toLong(), hash = token, modified = prior.modified?.plusSeconds(60))
    }

    @Test
    fun `open_read answers the length of the file served, cold and warm`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()

            val cold = openRead("/a.txt")
            val warm = openRead("/a.txt")

            assertEquals(5L, cold.size(), "a cold read: $cold")
            assertEquals(5L, warm.size(), "a warm read: $warm")
            assertEquals(5L, Files.size(Path.of(cold.getValue("cache_path").jsonPrimitive.content)), "it is the file's own length")
            assertNotNull(cold["etag"], "beside the etag: $cold")
        }

    @Test
    fun `open_read of an empty file answers size 0, not no size`() =
        runBlocking<Unit> {
            drive.seed("/empty.txt", ByteArray(0))
            scan()

            val reply = openRead("/empty.txt")

            assertEquals(0L, reply.size(), reply.toString())
        }

    @Test
    fun `after a cloud change the engine has learned, open_read answers the new length`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            assertEquals(5L, openRead("/a.txt").size())

            replaceInCloud("/a.txt", "world, longer".toByteArray(), token = "h-new")
            scan()
            val fresh = openRead("/a.txt")

            assertEquals(13L, fresh.size(), fresh.toString())
            assertEquals("world, longer", Files.readString(Path.of(fresh.getValue("cache_path").jsonPrimitive.content)))
        }

    @Test
    fun `a copy that holds an unsynced edit answers the edit's length and no etag`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            openRead("/a.txt")
            assertOk(call("""{"verb":"hydration.open_write_begin","path":"/a.txt","handle_id":"w-1"}"""))
            Files.write(engine.resolveCachePath("/a.txt"), "an edit of some length".toByteArray())

            val served = openRead("/a.txt")

            assertEquals(22L, served.size(), "the bytes served are the edit's: $served")
            assertFalse("etag" in served, served.toString())
        }

    @Test
    fun `open_write and open_write_begin replies carry no size`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            openRead("/a.txt")
            val cache = engine.resolveCachePath("/a.txt")

            val begin = call("""{"verb":"hydration.open_write_begin","path":"/a.txt"}""")
            val write = call("""{"verb":"hydration.open_write","handle_id":"w-2","path":"/a.txt","cache_path":${JsonPrimitive(cache.toString())}}""")

            assertOk(begin)
            assertOk(write)
            assertFalse("size" in begin, begin.toString())
            assertFalse("size" in write, write.toString())
        }

    @Test
    fun `a refused open_read carries no size`() =
        runBlocking<Unit> {
            val reply = call("""{"verb":"hydration.open_read","handle_id":"r-1","path":"/missing.txt"}""")

            assertEquals("unknown_path", reply["error"]?.jsonPrimitive?.content, reply.toString())
            assertFalse("size" in reply)
            assertTrue(reply["size"] == null)
        }
}
