package org.krost.unidrive.engine

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CloudItem
import org.krost.unidrive.ProviderException
import org.krost.unidrive.sync.EnumerateResult
import org.krost.unidrive.sync.EnumerationTracker
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.testing.TestScratch
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * gkrost/unidrive-cli#976, slice 1: the equivalence baseline of the mount's enumeration before its merge is fed from the gather in
 * bounded chunks. Each test pins what a pass leaves TODAY: every state.db row (any status, without its timestamps), the
 * `file_event phase=remote_change` lines, the pass's result and, where it matters, the recovery latch and the cursor. A streaming
 * merge must leave the same; a change to any expectation here is a change of the merge's outcome, not of its memory. The lines
 * are compared as a sorted list: which line comes first is not part of the outcome.
 *
 * The provider pages (pages of 2 items) and the merge commits 2 rows per transaction, so a page and a chunk boundary fall inside
 * every tree. The last test measures the entries a full listing holds at once through the counting fake (no heap sampling).
 */
class RemoteEnumerationBaselineTest {
    private lateinit var tmp: Path
    private lateinit var db: StateDatabase
    private val provider = CountingPagedProvider()

    private val log = LoggerFactory.getLogger(RemoteEnumerationBaselineTest::class.java) as Logger
    private val eventLogger = LoggerFactory.getLogger(FileEvents.LOGGER_NAME) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private var savedEventLevel: Level? = null

    // The largest item count the gather reported holding after a page (RemoteGather.Listener.onScanProgress).
    private var peakHeldByGather = 0

    @BeforeTest
    fun setUp() {
        tmp = TestScratch.directory("unidrive-976-baseline")
        db = StateDatabase(tmp.resolve("state.db"))
        db.initialize()
        provider.mergedRows = { db.getEntryCount() }
        savedEventLevel = eventLogger.level
        eventLogger.level = Level.DEBUG
        appender.start()
        eventLogger.addAppender(appender)
    }

    @AfterTest
    fun tearDown() {
        eventLogger.detachAppender(appender)
        appender.stop()
        eventLogger.level = savedEventLevel
        db.close()
        tmp.toFile().deleteRecursively()
    }

    private val gather by lazy {
        RemoteGather(
            provider = provider,
            db = db,
            guard =
                RemoteOperationGuard(
                    standingScope = emptyList(),
                    syncPaths = emptyList(),
                    excludePatterns = emptyList(),
                    maxConcurrentTransfers = 2,
                    matchesGlob = { _, _ -> false },
                ),
            options = RemoteGather.Options(providerId = "counting"),
            localTopAliases = { emptyMap() },
            listener =
                object : RemoteGather.Listener {
                    override fun onScanProgress(count: Int) {
                        if (count > peakHeldByGather) peakHeldByGather = count
                        provider.sample()
                    }
                },
            log = log,
        )
    }

    // One engine for the whole test, as the daemon keeps one: the bulk guard's corroboration lives in it.
    private val enumeration by lazy {
        RemoteEnumeration(
            gather = gather,
            db = db,
            tracker = EnumerationTracker(),
            reapGuards = RemoteEnumeration.ReapGuards(cachePathOf = { tmp.resolve("cache").resolve(it.removePrefix("/")) }),
            log = log,
            mergeChunkRows = 2,
        )
    }

    private fun file(
        id: String,
        path: String,
        parentId: String? = null,
    ) = CloudItem(
        id = id,
        name = path.substringAfterLast('/'),
        path = path,
        size = 7,
        isFolder = false,
        modified = Instant.parse("2026-11-11T09:00:00Z"),
        created = null,
        hash = "hash-$id",
        mimeType = null,
        parentId = parentId,
    )

    private fun folder(
        id: String,
        path: String,
        parentId: String? = null,
    ) = file(id, path, parentId).copy(isFolder = true, size = 0, hash = null)

    // The tree every scenario starts from: 7 items, 4 pages, 4 merge chunks.
    private val tree =
        listOf(
            folder("A", "/A"),
            file("a", "/A/a.txt", "A"),
            folder("s", "/A/sub", "A"),
            file("b", "/A/sub/b.txt", "s"),
            folder("C", "/C"),
            file("c", "/C/c.txt", "C"),
            file("r", "/r.txt"),
        )

    private suspend fun pass(
        items: List<CloudItem>,
        reset: Boolean = false,
    ): EnumerateResult {
        provider.items = items
        return enumeration.enumerate(reset = reset)
    }

    // The tree listed once, its log dropped: the starting point of a scenario.
    private suspend fun listTree() {
        assertEquals(true, pass(tree).ok)
        appender.list.clear()
        provider.resetCounters()
    }

    // Every row, whatever its status, without lastSynced (a clock reading), sorted by path.
    private fun rows(): List<String> =
        db.recovery.allEntriesAnyStatus().sortedBy { it.path }.map {
            "${it.path} ${it.status} id=${it.remoteId} remotePath=${it.remotePath} ${if (it.isFolder) "folder" else "file"} " +
                "size=${it.remoteSize} hash=${it.remoteHash} modified=${it.remoteModified} parent=${it.parentUuid}"
        }

    private fun remoteChanges(): List<String> =
        appender.list.map { it.formattedMessage }.filter { it.startsWith("file_event phase=remote_change ") }.sorted()

    private fun outcome(result: EnumerateResult) =
        "ok=${result.ok} upserted=${result.upserted} reaped=${result.reaped} complete=${result.complete} " +
            "recoveryPending=${result.recoveryPending} error=${result.error}"

    private fun latch() = db.getSyncState(RemoteGather.INCOMPLETE_ENUMERATION_KEY)

    // The rows the listed tree leaves (one per item, all alive).
    private val treeRows get() = tree.map { row(it.path, it.id) }

    @Test
    fun `baseline - a plain tree lists into one row per item and one changed line per path`() =
        runTest {
            val result = pass(tree)

            assertEquals("ok=true upserted=7 reaped=0 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(treeRows, rows())
            assertEquals(
                tree.map { "file_event phase=remote_change path=\"${it.path}\" state=changed" }.sorted(),
                remoteChanges(),
            )
            assertEquals(listOf<String?>(null), provider.passCursors, "a first pass lists the whole drive")
            assertEquals(4, provider.pages)
            assertEquals("false", latch(), "a complete full listing writes the latch down")
        }

    @Test
    fun `baseline - a folder renamed in a full listing moves its rows and is one renamed line`() =
        runTest {
            listTree()

            val renamed = tree.map { if (it.path == "/A" || it.path.startsWith("/A/")) it.copy(path = "/B" + it.path.removePrefix("/A")) else it }
            val result = pass(renamed, reset = true)

            assertEquals("ok=true upserted=2 reaped=0 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(MOVED_A_TO_B, rows(), "the old paths leave no tombstone: the rows moved")
            assertEquals(listOf("file_event phase=remote_change path=\"/B\" state=renamed from=/A kind=folder"), remoteChanges())
        }

    @Test
    fun `baseline - a folder renamed in a delta that names the folder alone moves its subtree`() =
        runTest {
            listTree()

            val result = pass(listOf(folder("A", "/B")))

            assertEquals("ok=true upserted=2 reaped=0 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(MOVED_A_TO_B, rows())
            assertEquals(listOf("file_event phase=remote_change path=\"/B\" state=renamed from=/A kind=folder"), remoteChanges())
        }

    @Test
    fun `baseline - a child listed in a later chunk cannot revive a deleted parent`() =
        runTest {
            listTree()
            val parent = folder("s", "/A/sub", "A").copy(deleted = true)
            val lateChild = file("late", "/A/sub/late.txt", "s")

            val result = pass(listOf(folder("A", "/A"), parent, lateChild))

            assertEquals(true, result.ok)
            val unaffected = { row: String -> !row.startsWith("/A/sub ") && !row.startsWith("/A/sub/b.txt ") }
            assertEquals(treeRows.filter(unaffected), rows().filter(unaffected))
            assertEquals(null, db.getEntry(lateChild.path))
            assertEquals("DELETED", db.recovery.allEntriesAnyStatus().single { it.path == parent.path }.status.name)
        }

    @Test
    fun `baseline - a folder tombstone in a delta reaps the folder and every row below it`() =
        runTest {
            listTree()

            val result = pass(listOf(folder("s", "/A/sub", "A").copy(deleted = true)))

            assertEquals("ok=true upserted=0 reaped=2 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(
                listOf(
                    row("/A", "A"),
                    row("/A/a.txt", "a"),
                    row("/A/sub", "s", "DELETED"),
                    row("/A/sub/b.txt", "b", "DELETED"),
                    row("/C", "C"),
                    row("/C/c.txt", "c"),
                    row("/r.txt", "r"),
                ),
                rows(),
                "the child the delta did not name is reaped with its folder (expandDeletedFolders)",
            )
            assertEquals(
                listOf(
                    "file_event phase=remote_change path=\"/A/sub\" state=deleted",
                    "file_event phase=remote_change path=\"/A/sub/b.txt\" state=deleted",
                ),
                remoteChanges(),
            )
        }

    @Test
    fun `baseline - a file moved to another folder keeps its row and is one renamed line`() =
        runTest {
            listTree()

            val result = pass(listOf(file("a", "/C/a.txt", "C")))

            assertEquals("ok=true upserted=2 reaped=0 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(
                listOf(
                    row("/A", "A"),
                    row("/A/sub", "s"),
                    row("/A/sub/b.txt", "b"),
                    row("/C", "C"),
                    row("/C/a.txt", "a"),
                    row("/C/c.txt", "c"),
                    row("/r.txt", "r"),
                ),
                rows(),
                "one row for the file, at its new path",
            )
            assertEquals(listOf("file_event phase=remote_change path=\"/C/a.txt\" state=renamed from=/A/a.txt kind=file"), remoteChanges())
        }

    @Test
    fun `baseline - a file absent from a complete full listing is reaped through its synthesized tombstone`() =
        runTest {
            listTree()

            val result = pass(tree.filterNot { it.id == "r" }, reset = true)

            assertEquals("ok=true upserted=0 reaped=1 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(R_REAPED, rows())
            assertEquals(listOf("file_event phase=remote_change path=\"/r.txt\" state=deleted"), remoteChanges())
        }

    @Test
    fun `baseline - an incomplete full listing sets the recovery latch and reaps nothing, the next pass relists and settles it`() =
        runTest {
            listTree()
            provider.complete = false

            val incomplete = pass(tree.filterNot { it.id == "r" }, reset = true)

            assertEquals("ok=true upserted=0 reaped=0 complete=false recoveryPending=true error=null", outcome(incomplete))
            assertEquals("true", latch())
            assertEquals(treeRows, rows(), "an incomplete listing reaps nothing")
            assertEquals(emptyList(), remoteChanges())

            appender.list.clear()
            provider.complete = true
            val recovery = pass(tree.filterNot { it.id == "r" })

            assertEquals("ok=true upserted=0 reaped=1 complete=true recoveryPending=false error=null", outcome(recovery))
            assertEquals(listOf<String?>(null, null), provider.passCursors, "the pass after the incomplete one lists the whole drive again")
            assertEquals("false", latch())
            assertEquals(R_REAPED, rows())
            assertEquals(listOf("file_event phase=remote_change path=\"/r.txt\" state=deleted"), remoteChanges())
        }

    @Test
    fun `baseline - a gather that fails after its first page changes no row and logs no change`() =
        runTest {
            listTree()
            val cursorBefore = gather.cursorState.deltaCursor
            provider.failAtPage = 1
            provider.failure = ProviderException("listing failed after one page")

            val result = pass(listOf(file("a", "/C/a.txt", "C"), file("n", "/n.txt"), file("m", "/m.txt")))

            assertEquals("ok=false upserted=0 reaped=0 complete=false recoveryPending=false error=listing failed after one page", outcome(result))
            assertEquals(treeRows, rows(), "the page that was gathered is not merged")
            assertEquals(emptyList(), remoteChanges())
            assertEquals("1", db.getSyncState(RemoteEnumeration.FAILURE_STREAK_KEY))
            assertEquals(cursorBefore, gather.cursorState.deltaCursor, "the stored cursor stays")
            assertEquals(1, provider.pages)
        }

    @Test
    fun `baseline - a full listing that fails after its first page keeps every row of the view`() =
        runTest {
            listTree()
            provider.failAtPage = 1
            provider.failure = ProviderException("listing failed after one page")

            val result = pass(tree.drop(2), reset = true)

            assertEquals("ok=false upserted=0 reaped=0 complete=false recoveryPending=false error=listing failed after one page", outcome(result))
            assertEquals(treeRows, rows(), "nothing absent from the partial listing is reaped")
            assertEquals(emptyList(), remoteChanges())
            assertEquals("false", latch(), "a failed gather leaves the latch as it was")
        }

    @Test
    fun `baseline - a gather that ends in an error that is no provider error changes no row and throws`() =
        runTest {
            listTree()
            provider.failAtPage = 1
            provider.failure = IllegalStateException("client bug after one page")

            assertFailsWith<IllegalStateException> { pass(listOf(file("a", "/C/a.txt", "C"), file("n", "/n.txt"), file("m", "/m.txt"))) }

            assertEquals(treeRows, rows())
            assertEquals(emptyList(), remoteChanges())
            assertEquals("1", db.getSyncState(RemoteEnumeration.FAILURE_STREAK_KEY))
        }

    @Test
    fun `baseline - a full listing of N items holds all N before the merge writes its first row`() =
        runTest {
            val n = 40
            provider.pageSize = 10
            val items = (0 until n).map { file("f$it", "/f$it.txt") }

            val result = pass(items)

            assertEquals(true, result.ok)
            assertEquals(n, db.getEntryCount(), "every item is a row after the pass")
            assertEquals(4, provider.pages)
            assertEquals(n, provider.delivered)
            // TODAY: the gather builds one map of the whole listing and the merge starts after the last page, so every
            // delivered item is held at once. A merge fed in chunks bounds this by a page plus a merge chunk (#976).
            assertEquals(n, provider.peakInFlight, "items handed out and not yet merged, at the peak")
            assertEquals(n, peakHeldByGather, "the gather's own count of what it holds after the last page")
            assertEquals(0, provider.sample(), "nothing is left unmerged after the pass")
        }

    private companion object {
        val FOLDERS = setOf("A", "s", "C")

        // One rendered row of the tree's item [id] at [path] (see rows()).
        fun row(
            path: String,
            id: String,
            status: String = "EXISTS",
        ): String {
            val kind = if (id in FOLDERS) "folder size=0 hash=null" else "file size=7 hash=hash-$id"
            return "$path $status id=$id remotePath=null $kind modified=2026-11-11T09:00:00Z parent=null"
        }

        val MOVED_A_TO_B =
            listOf(
                row("/B", "A"),
                row("/B/a.txt", "a"),
                row("/B/sub", "s"),
                row("/B/sub/b.txt", "b"),
                row("/C", "C"),
                row("/C/c.txt", "c"),
                row("/r.txt", "r"),
            )

        val R_REAPED =
            listOf(
                row("/A", "A"),
                row("/A/a.txt", "a"),
                row("/A/sub", "s"),
                row("/A/sub/b.txt", "b"),
                row("/C", "C"),
                row("/C/c.txt", "c"),
                row("/r.txt", "r", "DELETED"),
            )
    }
}
