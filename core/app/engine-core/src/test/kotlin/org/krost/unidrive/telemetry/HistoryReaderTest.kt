package org.krost.unidrive.telemetry

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.deleteIfExists
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.krost.unidrive.telemetry.HistoryOrderDirection.ASC
import org.krost.unidrive.telemetry.HistoryOrderDirection.DESC
import org.krost.unidrive.telemetry.HistoryOrderField.PATH
import org.krost.unidrive.telemetry.HistoryOrderField.RESULT
import org.krost.unidrive.telemetry.HistoryOrderField.SIZE
import org.krost.unidrive.telemetry.HistoryOrderField.TIME
import org.krost.unidrive.testing.TestScratch

class HistoryReaderTest {
    private lateinit var dir: Path
    private lateinit var db: Path
    private val opened = mutableListOf<TransferHistory>()
    private val readers = mutableListOf<HistoryReader>()
    private val wallMs = AtomicLong(1_700_000_000_000L)

    private fun open(): TransferHistory =
        TransferHistory.open("p1", db, clock = { wallMs.get() }).also { opened += it }

    private fun reader(history: TransferHistory): HistoryReader = history.openReader().also { readers += it }

    // A finished transfer: queued at [queuedAt], done at [finishedAt]; the history's clock is set for each call.
    private fun finished(
        history: TransferHistory,
        path: String,
        queuedAt: Long,
        finishedAt: Long,
        direction: TransferDirection = TransferDirection.UPLOAD,
        result: TransferResult = TransferResult.SUCCESS,
    ) {
        wallMs.set(queuedAt)
        val handle = history.begin(direction, path, bytesTotal = 10)
        wallMs.set(finishedAt)
        handle.finish(result, bytesDone = 10)
    }

    private fun paths(page: HistoryPage) = page.rows.map { it.path }

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("history-reader-test")
        db = dir.resolve("telemetry.db")
    }

    @AfterTest
    fun tearDown() {
        readers.forEach { runCatching { it.close() } }
        opened.forEach { runCatching { it.close() } }
        runCatching { Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { it.deleteIfExists() } } }
    }

    @Test
    fun `rows come newest first by finish instant, a running row by its queue instant`() {
        val history = open()
        finished(history, "/old", queuedAt = 1_000, finishedAt = 2_000)
        // Queued early, finished last: it sorts by when it finished.
        finished(history, "/slow", queuedAt = 500, finishedAt = 9_000)
        wallMs.set(5_000)
        history.begin(TransferDirection.UPLOAD, "/running").started()
        assertTrue(history.flush())

        assertEquals(listOf("/slow", "/running", "/old"), paths(reader(history).query(HistoryQuery())))
    }

    @Test
    fun `equal instants are ordered by operation id so the order is total`() {
        val history = open()
        repeat(5) { finished(history, "/f$it", queuedAt = 1_000, finishedAt = 2_000) }
        assertTrue(history.flush())
        val rows = reader(history).query(HistoryQuery()).rows
        assertEquals(rows.map { it.operationId }.sortedDescending(), rows.map { it.operationId })
    }

    @Test
    fun `a cursor pages without gaps or repeats while rows are inserted and finish between pages`() {
        val history = open()
        for (i in 1..10) finished(history, "/f$i", queuedAt = i * 1_000L, finishedAt = i * 1_000L + 10)
        assertTrue(history.flush())
        val reader = reader(history)

        val first = reader.query(HistoryQuery(limit = 4))
        assertEquals(listOf("/f10", "/f9", "/f8", "/f7"), paths(first))
        assertTrue(first.hasMore)

        // Rows arrive between the pages: newer than anything the client has, so they sort ahead of the cursor.
        for (i in 11..14) finished(history, "/f$i", queuedAt = i * 1_000L, finishedAt = i * 1_000L + 10)
        assertTrue(history.flush())

        val second = reader.query(HistoryQuery(limit = 4, after = HistoryCursor.of(first.rows.last())))
        assertEquals(listOf("/f6", "/f5", "/f4", "/f3"), paths(second), "the new rows moved nothing the client has not read")
        val third = reader.query(HistoryQuery(limit = 4, after = HistoryCursor.of(second.rows.last())))
        assertEquals(listOf("/f2", "/f1"), paths(third))
        assertFalse(third.hasMore)
        // The same cursor, after yet more rows, still answers the same page.
        finished(history, "/f15", queuedAt = 15_000, finishedAt = 15_010)
        assertTrue(history.flush())
        assertEquals(paths(second), paths(reader.query(HistoryQuery(limit = 4, after = HistoryCursor.of(first.rows.last())))))
    }

    @Test
    fun `a cursor stays valid after retention removed rows, also the one it names`() {
        val history = open()
        val base = 1_700_000_000_000L
        for (i in 1..6) finished(history, "/f$i", queuedAt = base + i * 1_000L, finishedAt = base + i * 1_000L + 10)
        assertTrue(history.flush())
        val reader = reader(history)
        val first = reader.query(HistoryQuery(limit = 2))
        assertEquals(listOf("/f6", "/f5"), paths(first))

        // Retention (90 days) takes the rows queued before base + 2.5 s: /f1 and /f2.
        wallMs.set(base + java.util.concurrent.TimeUnit.DAYS.toMillis(90) + 2_500)
        history.pruneNow()

        val rest = reader.query(HistoryQuery(limit = 10, after = HistoryCursor.of(first.rows.last())))
        assertEquals(listOf("/f4", "/f3"), paths(rest), "the page after the cursor is what is left, nothing shifted")
        // A cursor naming a row that is gone needs no row to stand on.
        assertEquals(emptyList(), paths(reader.query(HistoryQuery(after = HistoryCursor(base + 2_010, "x")))))
    }

    @Test
    fun `each filter narrows on its own and the filters combine`() {
        val history = open()
        finished(history, "/docs/a.txt", 1_000, 2_000, TransferDirection.UPLOAD, TransferResult.SUCCESS)
        finished(history, "/docs/b.txt", 3_000, 4_000, TransferDirection.DOWNLOAD, TransferResult.FAILED)
        finished(history, "/docs/sub/c.txt", 5_000, 6_000, TransferDirection.UPLOAD, TransferResult.SKIPPED)
        finished(history, "/photos/d.jpg", 7_000, 8_000, TransferDirection.DELETE, TransferResult.SUCCESS)
        finished(history, "/Docs/e.txt", 9_000, 10_000, TransferDirection.UPLOAD, TransferResult.CONFLICT)
        wallMs.set(11_000)
        history.begin(TransferDirection.DOWNLOAD, "/docs/f.txt").started()
        assertTrue(history.flush())
        val r = reader(history)

        assertEquals(
            listOf("/docs/f.txt", "/photos/d.jpg", "/docs/b.txt"),
            paths(r.query(HistoryQuery(directions = setOf(TransferDirection.DOWNLOAD, TransferDirection.DELETE)))),
        )
        assertEquals(listOf("/docs/b.txt"), paths(r.query(HistoryQuery(results = setOf(TransferResult.FAILED)))))
        assertEquals(listOf("/docs/f.txt"), paths(r.query(HistoryQuery(results = setOf(TransferResult.RUNNING)))))
        assertEquals(setOf("/docs/b.txt", "/docs/a.txt"), paths(r.query(HistoryQuery(results = setOf(TransferResult.FAILED, TransferResult.SUCCESS), pathPrefix = "/docs/"))).toSet())
        // A plain prefix, case-sensitive: /Docs/ is another folder, and a prefix is not a LIKE pattern.
        assertEquals(listOf("/docs/f.txt", "/docs/sub/c.txt", "/docs/b.txt", "/docs/a.txt"), paths(r.query(HistoryQuery(pathPrefix = "/docs/"))))
        assertEquals(listOf("/docs/sub/c.txt"), paths(r.query(HistoryQuery(pathPrefix = "/docs/sub"))))
        assertEquals(emptyList(), paths(r.query(HistoryQuery(pathPrefix = "/%"))))
        // from is inclusive, to is exclusive, against the finish instant (the queue instant of the running row).
        assertEquals(listOf("/docs/sub/c.txt", "/docs/b.txt"), paths(r.query(HistoryQuery(fromMs = 4_000, toMs = 7_000))))
        assertEquals(listOf("/docs/a.txt"), paths(r.query(HistoryQuery(toMs = 4_000))))
        assertEquals(
            listOf("/docs/sub/c.txt"),
            paths(r.query(HistoryQuery(directions = setOf(TransferDirection.UPLOAD), pathPrefix = "/docs/", fromMs = 5_000))),
        )
    }

    @Test
    fun `a path prefix counts characters, not bytes or UTF-16 units`() {
        val history = open()
        finished(history, "/😀/emoji.txt", 1_000, 2_000)
        finished(history, "/ä/umlaut.txt", 3_000, 4_000)
        assertTrue(history.flush())
        val r = reader(history)
        assertEquals(listOf("/😀/emoji.txt"), paths(r.query(HistoryQuery(pathPrefix = "/😀/"))))
        assertEquals(listOf("/ä/umlaut.txt"), paths(r.query(HistoryQuery(pathPrefix = "/ä"))))
    }

    @Test
    fun `a page says whether more rows exist from a row it read, not from its size`() {
        val history = open()
        for (i in 1..3) finished(history, "/f$i", i * 1_000L, i * 1_000L + 1)
        assertTrue(history.flush())
        val r = reader(history)
        assertFalse(r.query(HistoryQuery(limit = 3)).hasMore, "exactly a page: nothing follows")
        assertTrue(r.query(HistoryQuery(limit = 2)).hasMore)
        assertEquals(emptyList(), r.query(HistoryQuery(limit = 3, after = HistoryCursor(0, "x"))).rows)
    }

    @Test
    fun `the paging query seeks the time index and sorts nothing`() {
        val history = open()
        finished(history, "/a", 1_000, 2_000)
        assertTrue(history.flush())
        val plan =
            reader(history).explain(
                HistoryQuery(directions = setOf(TransferDirection.UPLOAD), after = HistoryCursor(5_000, "x"), limit = 50),
            ).joinToString(" | ")
        assertTrue("idx_transfers_time" in plan, plan)
        assertFalse("TEMP B-TREE" in plan, plan)
    }

    // gkrost/unidrive-cli#134: a result filter on the time index reads every row newer than the matches (a page of failed rows among
    // hundreds of thousands of successes, or the running rows of a long-lived file, took seconds). Each result is asked on its own.
    @Test
    fun `a result filter seeks its own index and does not scan the table`() {
        val history = open()
        finished(history, "/a", 1_000, 2_000, result = TransferResult.FAILED)
        assertTrue(history.flush())
        val r = reader(history)
        for (results in listOf(setOf(TransferResult.FAILED), setOf(TransferResult.RUNNING))) {
            val plan = r.explain(HistoryQuery(results = results, limit = 500)).joinToString(" | ")
            assertTrue("idx_transfers_result_time" in plan, plan)
            assertFalse("SCAN" in plan, plan)
            assertFalse("TEMP B-TREE" in plan, plan)
        }
        // Several results: one such query per result, merged; none of them scans.
        val several = r.explainEach(HistoryQuery(results = setOf(TransferResult.FAILED, TransferResult.CONFLICT), limit = 500))
        assertEquals(2, several.size)
        several.forEach { plan -> assertTrue("idx_transfers_result_time" in plan && "SCAN" !in plan, plan) }
    }

    @Test
    fun `several results page in one newest-first order across pages`() {
        val history = open()
        val kinds = listOf(TransferResult.FAILED, TransferResult.SUCCESS, TransferResult.CONFLICT, TransferResult.FAILED, TransferResult.CONFLICT, TransferResult.SUCCESS, TransferResult.FAILED)
        kinds.forEachIndexed { i, result -> finished(history, "/f$i", queuedAt = 1_000L + i, finishedAt = 2_000L + i, result = result) }
        assertTrue(history.flush())
        val r = reader(history)
        val wanted = setOf(TransferResult.FAILED, TransferResult.CONFLICT)

        val all = paths(r.query(HistoryQuery(results = wanted)))
        assertEquals(listOf("/f6", "/f4", "/f3", "/f2", "/f0"), all, "success rows are left out, the rest newest first")

        val seen = mutableListOf<String>()
        var cursor: HistoryCursor? = null
        do {
            val page = r.query(HistoryQuery(results = wanted, after = cursor, limit = 2))
            seen += paths(page)
            cursor = if (page.hasMore) HistoryCursor.of(page.rows.last()) else null
        } while (cursor != null)
        assertEquals(all, seen, "pages of two walk the same rows")
        assertEquals(false, r.query(HistoryQuery(results = wanted, limit = 5)).hasMore)
        assertEquals(true, r.query(HistoryQuery(results = wanted, limit = 4)).hasMore)
    }

    @Test
    fun `several results use one snapshot while a transfer finishes`() {
        val history = open()
        val transfer = history.begin(TransferDirection.UPLOAD, "/changing")
        transfer.started()
        assertTrue(history.flush())
        var reads = 0
        val r = HistoryReader(db) {
            if (++reads == 1) {
                transfer.finish(TransferResult.FAILED)
                assertTrue(history.flush())
            }
        }.also { readers += it }

        val query = HistoryQuery(results = linkedSetOf(TransferResult.RUNNING, TransferResult.FAILED), limit = 1)
        val page = r.query(query)
        assertEquals(listOf(TransferResult.RUNNING), page.rows.map { it.result })
        assertFalse(page.hasMore)
        assertEquals(listOf(TransferResult.FAILED), r.query(query).rows.map { it.result })
    }

    @Test
    fun `a failed merged read releases its snapshot`() {
        val history = open()
        val transfer = history.begin(TransferDirection.UPLOAD, "/changing")
        transfer.started()
        assertTrue(history.flush())
        var fail = true
        val r = HistoryReader(db) {
            if (fail) {
                fail = false
                error("interrupted read")
            }
        }.also { readers += it }
        val query = HistoryQuery(results = setOf(TransferResult.RUNNING, TransferResult.FAILED))
        assertFailsWith<IllegalStateException> { r.query(query) }
        transfer.finish(TransferResult.FAILED)
        assertTrue(history.flush())
        assertEquals(listOf(TransferResult.FAILED), r.query(query).rows.map { it.result })
    }

    @Test
    fun `a cursor token round-trips and a foreign one is refused`() {
        val cursor = HistoryCursor(1_700_000_000_123, "0a1b-2c.3d")
        assertEquals(cursor, HistoryCursor.decode(cursor.encode()))
        for (bad in listOf("", "not-a-cursor", "!!!", java.util.Base64.getUrlEncoder().encodeToString("2.1.x".toByteArray()), java.util.Base64.getUrlEncoder().encodeToString("1.nope.x".toByteArray()))) {
            assertNull(HistoryCursor.decode(bad), "'$bad' is not a cursor")
        }
    }

    @Test
    fun `reading goes through its own connection and does not wait for the writer thread`() {
        val history = open()
        finished(history, "/a", 1_000, 2_000)
        assertTrue(history.flush())
        val r = reader(history)
        // The writer has a backlog; a query on the reader's own connection answers from committed
        // rows without waiting for the writer thread. The queue drops instead of blocking, so how
        // many of the 2000 backlog rows are committed by the time the query runs is scheduling —
        // only that at least the flushed /a is visible is deterministic.
        repeat(2_000) { finished(history, "/bulk$it", 3_000L + it, 3_001L + it) }
        val during = r.query(HistoryQuery(limit = 5)).rows
        assertTrue(during.isNotEmpty(), "the reader answers from its own connection while the writer has a backlog")
        assertTrue(history.flush())
        assertEquals(HistoryQuery.MAX_LIMIT, r.query(HistoryQuery(limit = HistoryQuery.MAX_LIMIT)).rows.size)
    }

    @Test
    fun `a missing file is a read error, never an empty page`() {
        val missing = HistoryReader(dir.resolve("nothing-here.db")).also { readers += it }
        val failure = runCatching { missing.query(HistoryQuery()) }.exceptionOrNull()
        assertTrue(failure is java.sql.SQLException, "got $failure")
    }

    @Test
    fun `the tail numbers committed rows in order and announces none that were dropped`() {
        val history = open()
        val seen = CopyOnWriteArrayList<Pair<Long, TransferRow>>()
        history.addTailListener { seq, row -> seen += seq to row }
        assertEquals(0L, history.tailSeq)

        finished(history, "/a", 1_000, 2_000)
        finished(history, "/b", 3_000, 4_000)
        assertTrue(history.flush())

        assertEquals(listOf("/a", "/b"), seen.map { it.second.path })
        assertEquals(seen.map { it.first }, seen.map { it.first }.sorted(), "rising")
        assertEquals(seen.size.toLong(), history.tailSeq)
        assertEquals(seen.last().first, history.tailSeq)
        // A row announced is a row a reader finds.
        assertNotNull(reader(history).query(HistoryQuery(pathPrefix = "/b")).rows.singleOrNull())
    }

    @Test
    fun `a tail listener that throws loses nothing for the others or the file`() {
        val history = open()
        val seen = CopyOnWriteArrayList<String>()
        history.addTailListener { _, _ -> error("boom") }
        history.addTailListener { _, row -> seen += row.path }
        finished(history, "/a", 1_000, 2_000)
        assertTrue(history.flush())
        assertEquals(listOf("/a"), seen)
        assertEquals(1, reader(history).query(HistoryQuery()).rows.size)
    }

    // ── the non-default orders (gkrost/unidrive-cli#848) ─────────────────────────────────────────

    // A finished transfer with its own size; the history's clock is set for each call.
    private fun sized(
        history: TransferHistory,
        path: String,
        bytesTotal: Long?,
        result: TransferResult = TransferResult.SUCCESS,
    ) {
        wallMs.set(wallMs.get() + 1_000)
        val handle = history.begin(TransferDirection.UPLOAD, path, bytesTotal = bytesTotal)
        handle.started()
        handle.finish(result, bytesDone = bytesTotal)
    }

    private fun ordered(
        field: HistoryOrderField,
        direction: HistoryOrderDirection,
        limit: Int = HistoryQuery.DEFAULT_LIMIT,
        after: HistoryOrderCursor? = null,
        directions: Set<TransferDirection> = emptySet(),
        results: Set<TransferResult> = emptySet(),
    ) = HistoryQuery(
        directions = directions,
        results = results,
        order = HistoryOrder(field, direction),
        orderedAfter = after,
        limit = limit,
    )

    private fun sizedOrderRows(): TransferHistory {
        val history = open()
        sized(history, "/a.txt", 100)
        sized(history, "/b.txt", 20, result = TransferResult.FAILED)
        sized(history, "/c.txt", null, result = TransferResult.CONFLICT)
        sized(history, "/d.txt", 5, result = TransferResult.INTERRUPTED)
        sized(history, "/e.txt", 50, result = TransferResult.SKIPPED)
        assertTrue(history.flush())
        return history
    }

    @Test
    fun `the size order sorts by bytes with the unmeasured after every known value in both directions`() {
        val history = sizedOrderRows()
        val r = reader(history)
        assertEquals(listOf("/d.txt", "/b.txt", "/e.txt", "/a.txt", "/c.txt"), r.query(ordered(SIZE, ASC)).rows.map { it.path }, "smallest first, null last")
        assertEquals(listOf("/a.txt", "/e.txt", "/b.txt", "/d.txt", "/c.txt"), r.query(ordered(SIZE, DESC)).rows.map { it.path }, "largest first, null still last")
    }

    @Test
    fun `the result order follows the fixed rank, not the string bytes`() {
        val history = sizedOrderRows()
        val r = reader(history)
        // failed, conflict, interrupted, skipped, success — the contract's rank, never the result string's bytes.
        assertEquals(
            listOf("/b.txt", "/c.txt", "/d.txt", "/e.txt", "/a.txt"),
            r.query(ordered(RESULT, ASC)).rows.map { it.path },
        )
        assertEquals(
            listOf("/a.txt", "/e.txt", "/d.txt", "/c.txt", "/b.txt"),
            r.query(ordered(RESULT, DESC)).rows.map { it.path },
        )
    }

    @Test
    fun `the path order is unsigned byte order, ties by operation id in the order's direction`() {
        val history = open()
        sized(history, "/Z.txt", 1)
        sized(history, "/a.txt", 1)
        // A real tie: the same path twice, so the operation id alone decides their order. Their ids are random
        // UUIDs, so the assertion reads the ids the rows actually carry and compares against the sort of them.
        sized(history, "/a.txt", 1)
        sized(history, "/a.txt", 1)
        assertTrue(history.flush())
        val r = reader(history)
        assertEquals(listOf("/Z.txt", "/a.txt", "/a.txt", "/a.txt"), r.query(ordered(PATH, ASC)).rows.map { it.path }, "'Z' before 'a'")
        assertEquals(listOf("/a.txt", "/a.txt", "/a.txt", "/Z.txt"), r.query(ordered(PATH, DESC)).rows.map { it.path })
        val tieIds = r.query(ordered(PATH, ASC)).rows.drop(1).map { it.operationId }
        assertEquals(tieIds.sorted(), tieIds, "equal paths break by the operation id ascending under an ascending order")
        val descTieIds = r.query(ordered(PATH, DESC)).rows.dropLast(1).map { it.operationId }
        assertEquals(descTieIds.sortedDescending(), descTieIds, "and descending under a descending order")
    }

    @Test
    fun `time ascending pages oldest first`() {
        val history = open()
        for (i in 1..5) finished(history, "/f$i", queuedAt = i * 1_000L, finishedAt = i * 1_000L + 10)
        assertTrue(history.flush())
        assertEquals(listOf("/f1", "/f2", "/f3", "/f4", "/f5"), reader(history).query(ordered(TIME, ASC)).rows.map { it.path })
        assertEquals(listOf("/f5", "/f4", "/f3", "/f2", "/f1"), reader(history).query(ordered(TIME, DESC)).rows.map { it.path })
    }

    @Test
    fun `the ordered queries return the same rows the default order does`() {
        val history = sizedOrderRows()
        val r = reader(history)
        val every = r.query(HistoryQuery()).rows.map { it.path }.toSet()
        for (field in listOf(TIME, PATH, SIZE, RESULT)) {
            for (direction in listOf(ASC, DESC)) {
                assertEquals(every, r.query(ordered(field, direction)).rows.map { it.path }.toSet(), "$field $direction covers the history once")
            }
        }
    }

    @Test
    fun `an ordered cursor pages without gaps or repeats, sizes and nulls included`() {
        val history = open()
        for (i in 1..6) sized(history, "/f$i", i * 10L)
        sized(history, "/g-null", null)
        assertTrue(history.flush())
        val r = reader(history)

        val seen = ArrayList<String>()
        var cursor: HistoryOrderCursor? = null
        while (true) {
            val page = r.query(ordered(SIZE, ASC, limit = 2, after = cursor))
            seen += page.rows.map { it.path }
            if (page.rows.size < 2) break
            cursor =
                HistoryOrderCursor.of(
                    page.rows.last(),
                    HistoryOrder(SIZE, ASC),
                    HistoryOrderCursor.filterHash(emptySet(), emptySet(), null, null, null),
                )
        }
        assertEquals(listOf("/f1", "/f2", "/f3", "/f4", "/f5", "/f6", "/g-null"), seen, "every row once, in order, the null last")
    }

    @Test
    fun `size descending pages through the unmeasured rows after a cursor that sits on one`() {
        val history = open()
        sized(history, "/known-a", 30)
        sized(history, "/known-b", 10)
        for (i in 1..4) sized(history, "/null-$i", null)
        assertTrue(history.flush())
        val r = reader(history)

        val hash = HistoryOrderCursor.filterHash(emptySet(), emptySet(), null, null, null)
        for (direction in listOf(ASC, DESC)) {
            val seen = ArrayList<String>()
            var cursor: HistoryOrderCursor? = null
            while (true) {
                val page = r.query(ordered(SIZE, direction, limit = 1, after = cursor))
                seen += page.rows.map { it.path }
                if (!page.hasMore) break
                cursor = HistoryOrderCursor.of(page.rows.last(), HistoryOrder(SIZE, direction), hash)
            }
            assertEquals(6, seen.size, "$direction: a one-row page that ends inside the null tail must carry on; saw $seen")
            assertEquals(6, seen.toSet().size, "$direction: no row twice; saw $seen")
        }
    }

    @Test
    fun `an ordered cursor stays valid across a close and reopen`() {
        val history = sizedOrderRows()
        val r = reader(history)
        val first = r.query(ordered(SIZE, ASC, limit = 2))
        val cursor =
            HistoryOrderCursor.of(first.rows.last(), HistoryOrder(SIZE, ASC), HistoryOrderCursor.filterHash(emptySet(), emptySet(), null, null, null))
        r.close()
        history.close()

        val reopened = open()
        assertEquals(
            listOf("/e.txt", "/a.txt", "/c.txt"),
            reader(reopened).query(ordered(SIZE, ASC, limit = 3, after = cursor)).rows.map { it.path },
            "the restart left the pages where they were",
        )
    }

    @Test
    fun `the ordered queries respect the filters`() {
        val history = sizedOrderRows()
        val r = reader(history)
        assertEquals(
            listOf("/d.txt", "/b.txt"),
            r.query(ordered(SIZE, ASC, results = setOf(TransferResult.FAILED, TransferResult.INTERRUPTED))).rows.map { it.path },
            "the result filter narrows the ordered page",
        )
    }

    @Test
    fun `the paged path order seeks its index and the size order scans`() {
        val history = sizedOrderRows()
        val r = reader(history)
        // The paging query seeks: its cursor turns the order into a (path, operation_id) range on the index.
        val seeked = HistoryQuery(order = HistoryOrder(PATH, ASC), orderedAfter = HistoryOrderCursor.of(history.rows().first(), HistoryOrder(PATH, ASC), "0123456789abcdef"), limit = 5)
        val pathPlans = r.explainEach(seeked)
        assertTrue(pathPlans.single().contains("idx_transfers_path"), "the path order's page seeks its index: ${pathPlans.single()}")
        val timePlans = r.explainEach(ordered(TIME, ASC))
        assertTrue(timePlans.single().contains("idx_transfers_time"), "the time order seeks the time index: ${timePlans.single()}")
        // The size order sorts by the nulls-last expression, which no plain column index serves: it scans, and
        // what it scans is bounded by the retention (the path order's index exists because its key is a column).
    }

    @Test
    fun `the row and later-row reads the retry admission asks for are exact`() {
        val history = open()
        wallMs.set(1_000)
        val failed = history.begin(TransferDirection.UPLOAD, "/f.txt", maxAttempts = 3)
        failed.started()
        wallMs.set(2_000)
        failed.finish(TransferResult.FAILED, errorClass = "network")
        wallMs.set(3_000)
        val later = history.begin(TransferDirection.UPLOAD, "/f.txt")
        later.started()
        later.finish(TransferResult.SUCCESS)
        assertTrue(history.flush())
        val r = reader(history)
        assertEquals(failed.operationId, r.row(failed.operationId)?.operationId)
        assertNull(r.row("no-such-row"))
        assertTrue(r.hasLaterRow("/f.txt", 2_000, failed.operationId), "the later success supersedes")
        assertFalse(r.hasLaterRow("/f.txt", 3_000, later.operationId), "nothing is later than the newest row")
        assertFalse(r.hasLaterRow("/other.txt", 1, failed.operationId), "no row of another path counts")
    }

    // gkrost/unidrive-cli#1111: /a failed at 100 and succeeded at 200, /b failed at 150.
    private fun supersededFixture(history: TransferHistory) {
        finished(history, "/a", queuedAt = 90, finishedAt = 100, result = TransferResult.FAILED)
        finished(history, "/b", queuedAt = 140, finishedAt = 150, result = TransferResult.FAILED)
        finished(history, "/a", queuedAt = 190, finishedAt = 200, result = TransferResult.SUCCESS)
        assertTrue(history.flush())
    }

    @Test
    fun `superseded false lists only the rows no later row of the path follows`() {
        val history = open()
        supersededFixture(history)
        val r = reader(history)
        val failed = setOf(TransferResult.FAILED)

        assertEquals(listOf("/b"), paths(r.query(HistoryQuery(results = failed, superseded = false))))
        assertEquals(listOf("/b", "/a"), paths(r.query(HistoryQuery(results = failed))), "absent member is today's behaviour")
        assertEquals(listOf("/a", "/b"), paths(r.query(HistoryQuery(superseded = false))), "the newest row of each path")
        assertEquals(listOf("/a"), paths(r.query(HistoryQuery(superseded = true))), "true is the superseded ones")
        // It combines with the other filters.
        assertEquals(emptyList(), paths(r.query(HistoryQuery(results = failed, superseded = false, toMs = 150))))
        assertEquals(listOf("/b"), paths(r.query(HistoryQuery(results = failed, superseded = false, fromMs = 150, directions = setOf(TransferDirection.UPLOAD)))))
        assertEquals(emptyList(), paths(r.query(HistoryQuery(results = failed, superseded = false, directions = setOf(TransferDirection.DOWNLOAD)))))
        // Several results go through the merged per-result path.
        assertEquals(listOf("/a", "/b"), paths(r.query(HistoryQuery(results = setOf(TransferResult.FAILED, TransferResult.SUCCESS), superseded = false))))
    }

    @Test
    fun `superseded agrees with hasLaterRow for every row and pages to the same set as one page`() {
        val history = open()
        // 40 paths, each failed then (for even ones) succeeded later, interleaved so pages cut between them.
        for (i in 0 until 40) finished(history, "/p$i", queuedAt = 1_000L + i * 10, finishedAt = 1_005L + i * 10, result = TransferResult.FAILED)
        for (i in 0 until 40 step 2) finished(history, "/p$i", queuedAt = 5_000L + i * 10, finishedAt = 5_005L + i * 10, result = TransferResult.SUCCESS)
        assertTrue(history.flush())
        val r = reader(history)

        val all = r.query(HistoryQuery(limit = 500)).rows
        val expected = all.filter { !r.hasLaterRow(it.path, it.finishedAt ?: it.queuedAt, it.operationId) }.map { it.operationId }
        assertEquals(60, all.size)
        assertEquals(40, expected.size)
        val onePage = r.query(HistoryQuery(superseded = false, limit = 500)).rows.map { it.operationId }
        assertEquals(expected, onePage)

        val paged = ArrayList<String>()
        var cursor: HistoryCursor? = null
        do {
            val page = r.query(HistoryQuery(superseded = false, limit = 7, after = cursor))
            paged += page.rows.map { it.operationId }
            cursor = page.rows.lastOrNull()?.let { HistoryCursor.of(it) }.takeIf { page.hasMore }
        } while (cursor != null)
        assertEquals(expected, paged)
    }

    @Test
    fun `the superseded filter seeks the path index for the later row`() {
        val history = open()
        for (i in 0 until 300) finished(history, "/p${i % 50}", queuedAt = 1_000L + i * 10, finishedAt = 1_005L + i * 10)
        assertTrue(history.flush())
        val plan = reader(history).explain(HistoryQuery(superseded = false, limit = 100)).joinToString(" | ")
        assertTrue(plan.contains("idx_transfers_path"), "the correlated later-row lookup seeks the path index: $plan")
        assertFalse(plan.contains("SCAN later"), "the subquery is not a scan per row: $plan")
    }
}
