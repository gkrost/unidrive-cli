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
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * gkrost/unidrive-cli#976, slice 2: the mount's enumeration gathers into a change set on disk ([SpilledChanges]) and merges it from
 * there in chunks, so a pass holds one page and one merge chunk of items, not the whole tree. [RemoteEnumerationBaselineTest] pins
 * that the outcome is unchanged; this pins the bound and the cases that cross a chunk or end the gather early, each through the
 * spill (the spill's own figures are part of every test: a pass that bypasses it fails them).
 *
 * Pages of 2 items and merge chunks of 2 rows, as in the baseline, unless a test says otherwise.
 */
class RemoteEnumerationStreamingTest {
    private lateinit var tmp: Path
    private lateinit var db: StateDatabase
    private val provider = CountingPagedProvider()

    private val log = LoggerFactory.getLogger(RemoteEnumerationStreamingTest::class.java) as Logger
    private val eventLogger = LoggerFactory.getLogger(FileEvents.LOGGER_NAME) as Logger
    private val appender = ListAppender<ILoggingEvent>()
    private var savedEventLevel: Level? = null

    // Every pass's change set, in order, and what the current one held when the provider was last asked for a page.
    private val spills = mutableListOf<SpilledChanges>()
    private var spilledAtLastRequest = 0
    private var mergeChunkRows = 2

    @BeforeTest
    fun setUp() {
        tmp = TestScratch.directory("unidrive-976-stream")
        db = StateDatabase(tmp.resolve("state.db"))
        db.initialize()
        // Rows written, plus what the pass has on disk and the merge has not read back yet: an item the provider handed out
        // and that is in neither is held on the heap.
        provider.mergedRows = {
            val spill = spills.lastOrNull()
            spilledAtLastRequest = spill?.size ?: 0
            db.getEntryCount() + (spill?.let { it.size - it.chunkedOut } ?: 0)
        }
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
                        provider.sample()
                    }
                },
            log = log,
        )
    }

    private val enumeration by lazy {
        RemoteEnumeration(
            gather = gather,
            db = db,
            tracker = EnumerationTracker(),
            reapGuards = RemoteEnumeration.ReapGuards(cachePathOf = { tmp.resolve("cache").resolve(it.removePrefix("/")) }),
            log = log,
            mergeChunkRows = mergeChunkRows,
        ).also { e ->
            e.onSpillOpened = { spill ->
                spills += spill
                // The merge has read a chunk back and not written it yet: the moment the merge holds the most.
                spill.onChunk = { provider.sample() }
            }
        }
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

    // The baseline's tree: 7 items, 4 pages; sorted, the merge chunks are [/A /A/a.txt] [/A/sub /A/sub/b.txt] [/C /C/c.txt] [/r.txt].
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

    private suspend fun listTree() {
        assertEquals(true, pass(tree).ok)
        appender.list.clear()
        provider.resetCounters()
    }

    private fun rows(): List<String> =
        db.recovery.allEntriesAnyStatus().sortedBy { it.path }.map { "${it.path} ${it.status} id=${it.remoteId}" }

    private fun remoteChanges(): List<String> =
        appender.list.map { it.formattedMessage }.filter { it.startsWith("file_event phase=remote_change ") }.sorted()

    private fun outcome(result: EnumerateResult) =
        "ok=${result.ok} upserted=${result.upserted} reaped=${result.reaped} complete=${result.complete} " +
            "recoveryPending=${result.recoveryPending} error=${result.error}"

    private val spillFile get() = tmp.resolve(SpilledChanges.FILE_NAME)

    @Test
    fun `a full listing of N items never holds more than one merge chunk of items that are on no disk`() =
        runTest {
            val n = 40
            mergeChunkRows = 4
            provider.pageSize = 4
            val items = (0 until n).map { file("f$it", "/f$it.txt") }

            val result = pass(items)

            assertEquals(true, result.ok)
            assertEquals(n, db.getEntryCount(), "every item is a row after the pass")
            assertEquals(n, provider.delivered)
            assertEquals(n, spills.single().chunkedOut, "the merge read every item back from the spill")
            // The baseline held all 40 at once before the merge wrote its first row; each page now goes to disk as the gather
            // admits it, and the merge reads back one chunk at a time.
            assertEquals(mergeChunkRows, provider.peakInFlight, "items handed out and in neither a row nor the spill, at the peak")
            assertFalse(Files.exists(spillFile), "the spill goes with its pass")
        }

    @Test
    fun `a folder moved between parents that fall in different merge chunks takes its subtree along`() =
        runTest {
            listTree()

            // The folder alone, as a delta names it: its old parent /A is in the first chunk, its new parent /C in another.
            val result = pass(listOf(folder("s", "/C/sub", "C")))

            assertEquals("ok=true upserted=2 reaped=0 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(
                listOf(
                    "/A EXISTS id=A",
                    "/A/a.txt EXISTS id=a",
                    "/C EXISTS id=C",
                    "/C/c.txt EXISTS id=c",
                    "/C/sub EXISTS id=s",
                    "/C/sub/b.txt EXISTS id=b",
                    "/r.txt EXISTS id=r",
                ),
                rows(),
            )
            assertEquals(listOf("file_event phase=remote_change path=\"/C/sub\" state=renamed from=/A/sub kind=folder"), remoteChanges())
            assertEquals(1, spills.last().chunkedOut, "the delta went through the spill")
        }

    @Test
    fun `a full listing that moves a folder and a file across merge chunks keeps one row per item`() =
        runTest {
            listTree()

            // Sorted: [/A /A/a.txt] [/C /C/c.txt] [/C/sub /C/sub/b.txt] [/r.txt] [/z.txt]: the folder's old place and new
            // place, and the file's, are in different chunks; /r.txt moved to /z.txt.
            val moved =
                tree.map {
                    when (it.id) {
                        "s" -> it.copy(path = "/C/sub", parentId = "C")
                        "b" -> it.copy(path = "/C/sub/b.txt")
                        "r" -> it.copy(path = "/z.txt", name = "z.txt")
                        else -> it
                    }
                }
            val result = pass(moved, reset = true)

            assertEquals("ok=true upserted=4 reaped=0 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(
                listOf(
                    "/A EXISTS id=A",
                    "/A/a.txt EXISTS id=a",
                    "/C EXISTS id=C",
                    "/C/c.txt EXISTS id=c",
                    "/C/sub EXISTS id=s",
                    "/C/sub/b.txt EXISTS id=b",
                    "/z.txt EXISTS id=r",
                ),
                rows(),
                "the old paths leave no tombstone: the rows moved",
            )
            assertEquals(
                listOf(
                    "file_event phase=remote_change path=\"/C/sub\" state=renamed from=/A/sub kind=folder",
                    "file_event phase=remote_change path=\"/z.txt\" state=renamed from=/r.txt kind=file",
                ),
                remoteChanges(),
            )
            assertEquals(7, spills.last().chunkedOut)
        }

    @Test
    fun `the reap waits for the whole listing - a full listing that fails after two spilled pages reaps nothing`() =
        runTest {
            listTree()
            provider.failAtPage = 2
            provider.failure = ProviderException("listing failed after two pages")

            // /r.txt is absent from what was listed: a complete listing would reap it.
            val result = pass(tree.filterNot { it.id == "r" }, reset = true)

            assertEquals("ok=false upserted=0 reaped=0 complete=false recoveryPending=false error=listing failed after two pages", outcome(result))
            assertEquals(4, spilledAtLastRequest, "the two pages were on disk when the third failed")
            assertEquals(0, spills.last().chunkedOut, "the merge never ran")
            assertEquals(tree.map { "${it.path} EXISTS id=${it.id}" }.sorted(), rows())
            assertEquals(emptyList(), remoteChanges())
            assertFalse(Files.exists(spillFile), "the failed pass leaves no spill")
        }

    @Test
    fun `a gather that throws something that is no provider error closes the spill and changes no row`() =
        runTest {
            listTree()
            provider.failAtPage = 1
            provider.failure = IllegalStateException("client bug after one page")

            assertFailsWith<IllegalStateException> { pass(listOf(file("a", "/C/a.txt", "C"), file("n", "/n.txt"), file("m", "/m.txt"))) }

            assertEquals(2, spilledAtLastRequest, "the first page was on disk")
            assertEquals(0, spills.last().chunkedOut)
            assertEquals(tree.map { "${it.path} EXISTS id=${it.id}" }.sorted(), rows())
            assertEquals(emptyList(), remoteChanges())
            assertFalse(Files.exists(spillFile))
            provider.failAtPage = null
            assertEquals(true, pass(tree).ok, "the next pass opens a fresh spill")
            assertEquals(7, spills.last().chunkedOut)
        }

    @Test
    fun `an incomplete full listing through the spill sets the recovery latch and reaps nothing, the next one reaps`() =
        runTest {
            listTree()
            provider.complete = false

            val incomplete = pass(tree.filterNot { it.id == "r" }, reset = true)

            assertEquals("ok=true upserted=0 reaped=0 complete=false recoveryPending=true error=null", outcome(incomplete))
            assertEquals(6, spills.last().chunkedOut, "the six listed items were merged from the spill")
            assertEquals("true", db.getSyncState(RemoteGather.INCOMPLETE_ENUMERATION_KEY))
            assertEquals(tree.map { "${it.path} EXISTS id=${it.id}" }.sorted(), rows())

            provider.complete = true
            val recovery = pass(tree.filterNot { it.id == "r" })

            assertEquals("ok=true upserted=0 reaped=1 complete=true recoveryPending=false error=null", outcome(recovery))
            // Six listed items and the tombstone the absence sweep put into the spill for /r.txt.
            assertEquals(7, spills.last().chunkedOut)
            assertEquals("false", db.getSyncState(RemoteGather.INCOMPLETE_ENUMERATION_KEY))
            assertEquals("/r.txt DELETED id=r", rows().last())
            assertEquals(listOf("file_event phase=remote_change path=\"/r.txt\" state=deleted"), remoteChanges())
        }

    @Test
    fun `a folder tombstone in a delta expands into the spill and reaps the rows below it`() =
        runTest {
            listTree()

            val result = pass(listOf(folder("A", "/A").copy(deleted = true)))

            assertEquals("ok=true upserted=0 reaped=4 complete=true recoveryPending=false error=null", outcome(result))
            assertEquals(4, spills.last().size, "the tombstone and the three it expanded to")
            assertEquals(
                listOf("/A DELETED id=A", "/A/a.txt DELETED id=a", "/A/sub DELETED id=s", "/A/sub/b.txt DELETED id=b"),
                rows().filter { it.startsWith("/A") },
            )
            assertFalse(Files.exists(spillFile))
        }
}
