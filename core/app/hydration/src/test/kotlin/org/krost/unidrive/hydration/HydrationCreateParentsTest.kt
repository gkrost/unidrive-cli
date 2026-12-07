package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#445: `create_parents` on `hydration.create` and `hydration.rename` is mkdir -p of the folders above the
 * new path, with the semantics of mkdir's `"parents":true` (idempotent, one run per folder, a file in the way is `path_is_file`);
 * `hydration.open_write_begin` accepts the member and changes nothing. One test per invariant; through the wire, over the real
 * HydrationImpl and an in-memory remote.
 */
class HydrationCreateParentsTest {
    private val base: Path = TestScratch.directory("ud-create-parents")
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

    private suspend fun create(
        path: String,
        parents: Boolean,
        handle: String = "c-$path",
    ): JsonObject {
        val flag = if (parents) ""","create_parents":true""" else ""
        return call("""{"verb":"hydration.create","handle_id":"$handle","path":"$path"$flag}""")
    }

    private suspend fun rename(
        from: String,
        to: String,
        parents: Boolean,
    ): JsonObject {
        val flag = if (parents) ""","create_parents":true""" else ""
        return call("""{"verb":"hydration.rename","old_path":"$from","new_path":"$to"$flag}""")
    }

    private fun JsonObject.ok(): Boolean = getValue("ok").jsonPrimitive.content == "true"

    private fun JsonObject.error(): String? = this["error"]?.jsonPrimitive?.content

    private fun isFolderRow(path: String): Boolean = db.getEntry(path)?.isFolder == true

    // ---- create

    @Test
    fun `create with create_parents makes the whole missing chain above the file`() =
        runBlocking<Unit> {
            val reply = create("/a/b/c/new.txt", parents = true)

            assertTrue(reply.ok(), reply.toString())
            assertEquals(listOf("/a", "/a/b", "/a/b/c"), drive.createdFolders.toList(), "outermost first, each once")
            assertTrue(listOf("/a", "/a/b", "/a/b/c").all { isFolderRow(it) })
            assertNotNull(db.getEntry("/a/b/c/new.txt"), "the file's row exists")
            assertTrue(Files.exists(Path.of(reply.getValue("cache_path").jsonPrimitive.content)))
        }

    @Test
    fun `create without create_parents still answers parent_not_found and makes no folder`() =
        runBlocking<Unit> {
            val reply = create("/a/b/new.txt", parents = false)

            assertEquals("parent_not_found", reply.error(), reply.toString())
            assertTrue(drive.createdFolders.isEmpty(), "nothing was asked of the provider")
            assertNull(db.getEntry("/a"))
        }

    @Test
    fun `create with create_parents is idempotent over a parent that is there`() =
        runBlocking<Unit> {
            drive.seedFolder("/docs")
            scan()

            val reply = create("/docs/new.txt", parents = true)

            assertTrue(reply.ok(), reply.toString())
            assertTrue(drive.createdFolders.isEmpty(), "the folder is there: the provider is not asked again")
        }

    @Test
    fun `create with create_parents under a parent that is a file answers path_is_file and makes nothing`() =
        runBlocking<Unit> {
            drive.seed("/f", "x".toByteArray())
            scan()

            val reply = create("/f/new.txt", parents = true)

            assertEquals("path_is_file", reply.error(), reply.toString())
            assertTrue(drive.createdFolders.isEmpty())
            assertNull(db.getEntry("/f/new.txt"), "no row below a file")
        }

    @Test
    fun `create with create_parents with a file higher up the chain answers path_is_file and makes no folder below it`() =
        runBlocking<Unit> {
            drive.seed("/f", "x".toByteArray())
            scan()

            val reply = create("/f/sub/deeper/new.txt", parents = true)

            assertEquals("path_is_file", reply.error(), reply.toString())
            assertTrue(drive.createdFolders.isEmpty(), "nothing is made below a file: ${drive.createdFolders}")
            assertNull(db.getEntry("/f/sub"))
        }

    @Test
    fun `create under a parent that is a file without create_parents keeps its old answer`() =
        runBlocking<Unit> {
            drive.seed("/f", "x".toByteArray())
            scan()

            val reply = create("/f/new.txt", parents = false)

            assertEquals("parent_not_found", reply.error(), reply.toString())
        }

    @Test
    fun `create_parents leaves the other refusals of create as they are and makes no folder for them`() =
        runBlocking<Unit> {
            drive.seedFolder("/docs")
            drive.seed("/docs/there.txt", "x".toByteArray())
            scan()

            val exists = create("/docs/there.txt", parents = true)
            val invalid = create("/new/../x.txt", parents = true)

            assertEquals("path_exists", exists.error(), exists.toString())
            assertEquals("invalid_path", invalid.error(), invalid.toString())
            assertTrue(drive.createdFolders.isEmpty(), "a refused create makes no folder: ${drive.createdFolders}")
        }

    @Test
    fun `concurrent creates under one missing parent make the parent once`() =
        runBlocking<Unit> {
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            drive.createFolderReached = reached
            drive.createFolderRelease = release

            val first = async { create("/p/one.txt", parents = true) }
            withTimeout(TIMEOUT_MS) { reached.await() }
            // The first create is inside the provider's createFolder("/p"); the others arrive while it is held.
            val others = listOf("/p/two.txt", "/p/three.txt", "/p/one-more.txt").map { async { create(it, parents = true) } }
            repeat(SETTLE_YIELDS) { yield() }
            release.complete(Unit)
            val replies = listOf(first) + others

            val results = replies.awaitAll()

            assertTrue(results.all { it.ok() }, results.toString())
            assertEquals(listOf("/p"), drive.createdFolders.toList(), "one provider create for the shared parent")
            assertTrue(listOf("/p/one.txt", "/p/two.txt", "/p/three.txt", "/p/one-more.txt").all { db.getEntry(it) != null })
        }

    @Test
    fun `a create and a mkdir of the same missing parent share one run`() =
        runBlocking<Unit> {
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            drive.createFolderReached = reached
            drive.createFolderRelease = release

            val mkdir = async { call("""{"verb":"hydration.mkdir","path":"/p","parents":true}""") }
            withTimeout(TIMEOUT_MS) { reached.await() }
            val create = async { create("/p/new.txt", parents = true) }
            repeat(SETTLE_YIELDS) { yield() }
            release.complete(Unit)

            val results = listOf(mkdir.await(), create.await())

            assertTrue(results.all { it.ok() }, results.toString())
            assertEquals(listOf("/p"), drive.createdFolders.toList())
        }

    // ---- rename

    @Test
    fun `a move into the source folder cannot create destination parents`() =
        runBlocking<Unit> {
            drive.seedFolder("/docs")
            scan()

            val reply = rename("/docs", "/docs/new/moved", parents = true)

            assertEquals("invalid_path", reply.error(), reply.toString())
            assertTrue(drive.createdFolders.isEmpty())
            assertTrue(isFolderRow("/docs"))
            assertNull(db.getEntry("/docs/new"))
        }

    @Test
    fun `rename with create_parents makes the chain above the new path and moves the file`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()

            val reply = rename("/a.txt", "/x/y/a.txt", parents = true)

            assertTrue(reply.ok(), reply.toString())
            assertEquals(listOf("/x", "/x/y"), drive.createdFolders.toList())
            assertTrue(isFolderRow("/x") && isFolderRow("/x/y"))
            assertNotNull(db.getEntry("/x/y/a.txt"))
            assertNull(db.getEntry("/a.txt"))
            assertTrue("/x/y/a.txt" in drive.remote, "the move reached the cloud")
        }

    @Test
    fun `rename into a missing parent chain without create_parents answers new_parent_not_found and changes nothing`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()

            val reply = rename("/a.txt", "/x/y/a.txt", parents = false)

            assertEquals("new_parent_not_found", reply.error(), reply.toString())
            assertTrue(drive.createdFolders.isEmpty())
            assertNotNull(db.getEntry("/a.txt"))
        }

    @Test
    fun `rename with create_parents under a parent that is a file answers path_is_file and moves nothing`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            drive.seed("/f", "x".toByteArray())
            scan()

            val direct = rename("/a.txt", "/f/a.txt", parents = true)
            val higher = rename("/a.txt", "/f/sub/a.txt", parents = true)

            assertEquals("path_is_file", direct.error(), direct.toString())
            assertEquals("path_is_file", higher.error(), higher.toString())
            assertTrue(drive.createdFolders.isEmpty(), "nothing is made below a file: ${drive.createdFolders}")
            assertNotNull(db.getEntry("/a.txt"), "the source stays")
        }

    @Test
    fun `rename with create_parents of a source that is not there makes no folder`() =
        runBlocking<Unit> {
            val reply = rename("/missing.txt", "/x/y/a.txt", parents = true)

            assertEquals("old_path_not_found", reply.error(), reply.toString())
            assertTrue(drive.createdFolders.isEmpty())
        }

    @Test
    fun `concurrent renames into one missing parent make the parent once`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "a".toByteArray())
            drive.seed("/b.txt", "b".toByteArray())
            scan()
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            drive.createFolderReached = reached
            drive.createFolderRelease = release

            val first = async { rename("/a.txt", "/n/a.txt", parents = true) }
            withTimeout(TIMEOUT_MS) { reached.await() }
            val second = async { rename("/b.txt", "/n/b.txt", parents = true) }
            repeat(SETTLE_YIELDS) { yield() }
            release.complete(Unit)

            val results = listOf(first.await(), second.await())

            assertTrue(results.all { it.ok() }, results.toString())
            assertEquals(listOf("/n"), drive.createdFolders.toList())
        }

    // ---- name spellings of the folders a failed verb made (gkrost/unidrive-cli#24, #445)

    private val dirNfc = "/dir" + String(intArrayOf(0xE9), 0, 1)
    private val dirNfd = "/dire" + String(intArrayOf(0x301), 0, 1)
    private val fileNfc = "caf" + String(intArrayOf(0xE9), 0, 1) + ".txt"
    private val fileNfd = "cafe" + String(intArrayOf(0x301), 0, 1) + ".txt"

    @Test
    fun `materialised parent keeps its spelling claim when the final step fails`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            drive.moveFailure = RuntimeException("move refused")

            val failed = rename("/a.txt", "$dirNfd/a.txt", parents = true)

            assertFalse(failed.ok(), failed.toString())
            assertTrue(isFolderRow(dirNfc), "the parent that was made stays")
            assertNotNull(db.getEntry("/a.txt"), "the source stays")
            val later = create("$dirNfc/other.txt", parents = true)
            assertEquals("name_clash", later.error(), "the first spelling of the parent still holds: $later")
            assertTrue(create("$dirNfd/other.txt", parents = true).ok(), "its own spelling keeps working")
        }

    @Test
    fun `a parent that was never made does not keep its spelling claim when the verb fails`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            drive.createFolderFailure = RuntimeException("folder refused")

            val failed = rename("/a.txt", "$dirNfd/a.txt", parents = true)

            assertFalse(failed.ok(), failed.toString())
            assertNull(db.getEntry(dirNfc), "no folder was made")
            drive.createFolderFailure = null
            val later = create("$dirNfc/other.txt", parents = true)
            assertTrue(later.ok(), "the spelling was given back: $later")
        }

    @Test
    fun `the final name of a failed rename does not keep its spelling claim though its parent does`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()
            drive.moveFailure = RuntimeException("move refused")

            val failed = rename("/a.txt", "$dirNfd/$fileNfd", parents = true)

            assertFalse(failed.ok(), failed.toString())
            val later = create("$dirNfd/$fileNfc", parents = true)
            assertTrue(later.ok(), "the leaf's spelling was given back: $later")
        }

    // ---- open_write_begin

    @Test
    fun `open_write_begin accepts create_parents and never makes a file or a folder`() =
        runBlocking<Unit> {
            drive.seed("/a.txt", "hello".toByteArray())
            scan()

            val missing = call("""{"verb":"hydration.open_write_begin","path":"/x/y/new.txt","create_parents":true}""")
            val there = call("""{"verb":"hydration.open_write_begin","path":"/a.txt","create_parents":true}""")

            assertEquals("unknown_path", missing.error(), missing.toString())
            assertTrue(there.ok(), there.toString())
            assertTrue(drive.createdFolders.isEmpty())
            assertNull(db.getEntry("/x"))
            assertFalse(db.getEntry("/a.txt")?.isFolder ?: true)
        }

    private companion object {
        // Turns of the event loop given to a second caller to reach the first one's run (a bounded count, not a wait on time).
        const val SETTLE_YIELDS = 500

        // Only a failing run waits this long: the first caller never reaches the provider.
        const val TIMEOUT_MS = 10_000L
    }
}
