package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.EntryStatus
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#606: the `hydration_stats` satellite table of state.db. The columns' semantics (first/count/
 * last_type on placement, last on the batched access reports), the write-amplification guard (one transaction for a
 * whole batch of reports), the prune with the tombstones, and the additive in-place schema upgrade. Real database
 * files in a scratch folder, never a profile's own state.db.
 */
class HydrationStatsTableTest {
    private lateinit var dir: Path
    private lateinit var dbFile: Path
    private lateinit var db: StateDatabase

    // A minute-rounded stamp, the shape noteHydrationAccesses keeps.
    private val now: Long = 1_765_000_000_000L

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-hydration-stats")
        dbFile = dir.resolve("state.db")
        db = StateDatabase(dbFile).also { it.initialize() }
    }

    @AfterTest
    fun tearDown() {
        db.close()
        dir.toFile().deleteRecursively()
    }

    private fun alive(path: String) =
        db.upsertEntry(
            SyncEntry(
                path = path,
                remoteId = "id-$path",
                remoteHash = "h",
                remoteSize = 1,
                remoteModified = Instant.ofEpochMilli(now),
                localMtime = 1,
                localSize = 1,
                isFolder = false,
                isPinned = false,
                isHydrated = false,
                lastSynced = Instant.ofEpochMilli(now),
            ),
        )

    private fun tombstone(
        path: String,
        lastSynced: Instant,
    ) = db.upsertEntry(
        SyncEntry(
            path = path,
            remoteId = "id-$path",
            remoteHash = "h",
            remoteSize = 1,
            remoteModified = lastSynced,
            localMtime = 1,
            localSize = 1,
            isFolder = false,
            isPinned = false,
            isHydrated = false,
            lastSynced = lastSynced,
            status = EntryStatus.DELETED,
        ),
    )

    private fun calls(method: String): Long = db.holds.snapshot().firstOrNull { it.method == method }?.calls ?: 0

    // A minute-rounded stamp, the shape noteHydrationAccesses keeps (`now` itself is not minute-aligned).
    private fun minuteOf(ms: Long) = ms - ms % ACCESS_TIME_PRECISION_MS

    @Test
    fun `a placement writes first count and last_type for the path`() {
        db.recordHydrationPlacement("/a.txt", "read", atMs = now)
        db.recordHydrationPlacement("/a.txt", "hydrate", atMs = now + 5_000)
        db.recordHydrationPlacement("/a.txt", "hydrate", atMs = now + 9_000)

        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT path, first, last, count, last_type FROM hydration_stats WHERE path = '/a.txt'").use { rs ->
                    assertTrue(rs.next(), "the row exists")
                    assertEquals(now, rs.getLong("first"), "the first placement stamps first, a later one never moves it")
                    assertEquals(now, rs.getLong("last"), "a placement does not move last: the access path owns it")
                    assertEquals(3L, rs.getLong("count"), "every placement raises the count")
                    assertEquals("hydrate", rs.getString("last_type"), "the last placement's kind wins")
                }
            }
        }
        val summary = db.hydrationStatsSummary()
        assertEquals(1, summary?.paths)
        assertEquals(3L, summary?.placements)
    }

    @Test
    fun `reported accesses move last with minute precision and monotonic max`() {
        db.noteHydrationAccesses(mapOf("/a.txt" to now + 90_000, "/b.txt" to now + 30_500))
        db.noteHydrationAccesses(mapOf("/b.txt" to now + 30_100)) // an out-of-order report: never moves last back

        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT path, first, last FROM hydration_stats ORDER BY path").use { rs ->
                    rs.next()
                    assertEquals("/a.txt", rs.getString("path"))
                    assertEquals(minuteOf(now + 90_000), rs.getLong("last"), "minute precision: the seconds are cut")
                    rs.next()
                    assertEquals("/b.txt", rs.getString("path"))
                    assertEquals(minuteOf(now + 30_500), rs.getLong("last"), "the out-of-order report did not move last back")
                }
            }
        }
        assertEquals(minuteOf(now + 90_000), db.hydrationStatsSummary()?.lastAccessAtMs)
    }

    @Test
    fun `a batch of reported accesses costs one write`() {
        val times = (0 until 50).associate { "/r$it.txt" to now + it }

        db.noteHydrationAccesses(times)

        assertEquals(1L, calls("noteHydrationAccesses"), "one transaction for the whole map: the write-amplification guard")
        assertEquals(50, db.hydrationStatsSummary()?.paths, "every path of the batch landed")
    }

    @Test
    fun `purged tombstones take their stats rows with them`() {
        alive("/kept.txt")
        alive("/gone.txt")
        db.recordHydrationPlacement("/kept.txt", "read", atMs = now)
        db.recordHydrationPlacement("/gone.txt", "read", atMs = now)
        val old = Instant.ofEpochMilli(now).minus(Duration.ofDays(45))
        tombstone("/gone.txt", lastSynced = old)

        assertEquals(1, db.purgeExpiredTombstones(30, Instant.ofEpochMilli(now)), "the tombstone went")

        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT path FROM hydration_stats ORDER BY path").use { rs ->
                    rs.next()
                    assertEquals("/kept.txt", rs.getString("path"), "the purged path's statistics went with its tombstone, the kept path's stayed")
                    assertFalse(rs.next(), "no second row")
                }
            }
        }
    }

    @Test
    fun `the table is created WITHOUT ROWID and an older file gains it in place`() {
        alive("/kept.txt") // a row the older build's file holds: the upgrade must not touch it

        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT sql FROM sqlite_master WHERE name = 'hydration_stats'").use { rs ->
                    rs.next()
                    assertTrue(rs.getString(1).trimEnd().endsWith("WITHOUT ROWID"), "the narrow path-keyed rows are clustered: ${rs.getString(1)}")
                }
            }
        }

        // An older build's file: exactly this schema minus the table the older build did not know, with its rows.
        db.close()
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { it.executeUpdate("DROP TABLE hydration_stats") }
        }
        db = StateDatabase(dbFile).also { it.initialize() }

        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM sqlite_master WHERE name = 'hydration_stats'").use { rs ->
                    rs.next()
                    assertEquals(1, rs.getInt(1), "the next open creates the table where it is missing")
                }
                st.executeQuery("SELECT path FROM alive_entries").use { rs ->
                    rs.next()
                    assertEquals("/kept.txt", rs.getString("path"), "the open touched nothing else")
                }
            }
        }
        assertNull(db.hydrationStatsSummary(), "the recreated table is empty: an older file simply has no record")
    }
}
