package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1162: [StateDatabase.pathsRefusedParentGone] runs after every finished upload, once per folder above it, and
 * `instr()` made it read every alive row. The partial index of the few refused rows answers it now; these tests pin the plan (the
 * path index is not walked), the answer, and that a file that predates the index gets it at its next open.
 */
class StateDatabaseRefusedParentGoneTest {
    private fun entry(path: String) =
        SyncEntry(
            path = path,
            remotePath = null,
            remoteId = "r$path",
            remoteHash = null,
            remoteSize = 0,
            remoteModified = null,
            localMtime = 1,
            localSize = 1,
            isFolder = false,
            isPinned = false,
            isHydrated = true,
            lastSynced = Instant.parse("2026-11-30T12:00:00Z"),
        )

    private fun open(dbPath: Path) = StateDatabase(dbPath).also { it.initialize() }

    private fun queryPlan(
        dbPath: Path,
        sql: String,
    ): List<String> =
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
            conn.createStatement().use { stmt ->
                val rs = stmt.executeQuery("EXPLAIN QUERY PLAN $sql")
                generateSequence { if (rs.next()) rs.getString("detail") else null }.toList()
            }
        }

    private fun refuseParentGone(
        db: StateDatabase,
        path: String,
        folder: String,
        legacy: Boolean = false,
    ) {
        val stamp = if (legacy) "1|1|parent_gone: $folder" else "1|1|${Long.MAX_VALUE}|parent_gone: $folder"
        assertTrue(db.markUploadRefused(path, stamp))
    }

    @Test
    fun `the refused rows are found through their partial index, never by walking the path index`() {
        val dbPath = TestScratch.directory("ud-refused-plan").resolve("state.db")
        val db = open(dbPath)
        try {
            (1..2_000).forEach { db.upsertEntry(entry("/d${it % 40}/f$it.txt")) }
            refuseParentGone(db, "/d1/f1.txt", "/d1")
            val plan = queryPlan(dbPath, RefusedUploadsSql.PATHS_REFUSED_PARENT_GONE)

            assertTrue(plan.any { it.contains("idx_sync_entries_upload_refused") }, "the partial index of refused rows answers: $plan")
            assertTrue(plan.none { it.contains("idx_sync_entries_path_alive") }, "the path index is not walked: $plan")
            assertTrue(plan.none { it.startsWith("SCAN sync_entries") && !it.contains("idx_sync_entries_upload_refused") }, "no scan of the table: $plan")
        } finally {
            db.close()
        }
    }

    @Test
    fun `a folder gets the rows refused for exactly that folder, in path order, both stamp shapes`() {
        val db = open(TestScratch.directory("ud-refused-answer").resolve("state.db"))
        try {
            listOf("/a/z.txt", "/a/b/y.txt", "/a/x.txt", "/ab/w.txt", "/c/v.txt", "/c/u.txt").forEach { db.upsertEntry(entry(it)) }
            refuseParentGone(db, "/a/z.txt", "/a")
            refuseParentGone(db, "/a/b/y.txt", "/a", legacy = true)
            refuseParentGone(db, "/a/x.txt", "/a")
            refuseParentGone(db, "/ab/w.txt", "/ab") // a longer folder name that starts the same
            assertTrue(db.markUploadRefused("/c/v.txt", "1|1|${System.currentTimeMillis()}|plan limit")) // refused, but not parent_gone

            assertEquals(listOf("/a/b/y.txt", "/a/x.txt", "/a/z.txt"), db.pathsRefusedParentGone("/a"))
            assertEquals(listOf("/ab/w.txt"), db.pathsRefusedParentGone("/ab"))
            assertEquals(emptyList(), db.pathsRefusedParentGone("/c"))
            assertEquals(emptyList(), db.pathsRefusedParentGone("/nothing"))

            assertTrue(db.clearUploadRefusal("/a/x.txt"))
            assertEquals(listOf("/a/b/y.txt", "/a/z.txt"), db.pathsRefusedParentGone("/a"))
        } finally {
            db.close()
        }
    }

    @Test
    fun `a state file that predates the index gets it at its next open, rows kept`() {
        val dbPath = TestScratch.directory("ud-refused-upgrade").resolve("state.db")
        val first = open(dbPath)
        try {
            first.upsertEntry(entry("/a/f.txt"))
            refuseParentGone(first, "/a/f.txt", "/a")
        } finally {
            first.close()
        }
        DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
            conn.createStatement().use { it.executeUpdate("DROP INDEX idx_sync_entries_upload_refused") }
        }

        val again = open(dbPath)
        try {
            assertEquals(listOf("/a/f.txt"), again.pathsRefusedParentGone("/a"))
        } finally {
            again.close()
        }
        val indexes =
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
                conn.createStatement().use { stmt ->
                    val rs = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='index' AND tbl_name='sync_entries'")
                    generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                }
            }
        assertTrue("idx_sync_entries_upload_refused" in indexes, "the index is back: $indexes")
    }
    @Test
    fun `the counts of refused rows read from the same partial index at every upload snapshot`() {
        val dbPath = TestScratch.directory("ud-refused-counts-plan").resolve("state.db")
        val db = open(dbPath)
        try {
            (1..2_000).forEach { db.upsertEntry(entry("/d${it % 40}/f$it.txt")) }
            refuseParentGone(db, "/d1/f1.txt", "/d1")
            val plan = queryPlan(dbPath, PARENT_GONE_COUNT_SQL)

            assertTrue(plan.any { it.contains("idx_sync_entries_upload_refused") }, "the partial index of refused rows answers: $plan")
            assertTrue(plan.none { it.contains("idx_sync_entries_path_alive") }, "the path index is not walked: $plan")
            assertEquals(mapOf("/d1" to 1), db.parentGoneRefusalCounts())
        } finally {
            db.close()
        }
    }

    @Test
    fun `several folders are answered by one read, each row with the stamp it carries`() {
        val db = open(TestScratch.directory("ud-refused-batch").resolve("state.db"))
        try {
            listOf("/a/z.txt", "/a/b/y.txt", "/ab/w.txt", "/c/v.txt", "/d/u.txt").forEach { db.upsertEntry(entry(it)) }
            refuseParentGone(db, "/a/z.txt", "/a")
            refuseParentGone(db, "/a/b/y.txt", "/a/b", legacy = true)
            refuseParentGone(db, "/ab/w.txt", "/ab")
            refuseParentGone(db, "/c/v.txt", "/c")
            assertTrue(db.markUploadRefused("/d/u.txt", "1|1|${System.currentTimeMillis()}|plan limit"))

            val rows = db.refusedParentGone(listOf("/a", "/a/b", "/d"))
            assertEquals(listOf("/a/b/y.txt", "/a/z.txt"), rows.map { it.path }, "exactly the rows refused for those folders, in path order")
            assertEquals("1|1|parent_gone: /a/b", rows.first().stamp)
            assertEquals(emptyList(), db.refusedParentGone(emptyList()))
            assertEquals(listOf("/ab/w.txt"), db.refusedParentGone(listOf("/ab")).map { it.path })
        } finally {
            db.close()
        }
    }

    @Test
    fun `an offer made for a refusal that another has replaced since leaves the newer one`() {
        val db = open(TestScratch.directory("ud-refused-stale").resolve("state.db"))
        try {
            db.upsertEntry(entry("/a/f.txt"))
            refuseParentGone(db, "/a/f.txt", "/a")
            val observed = db.refusedParentGone(listOf("/a")).single().stamp

            // Between the lookup and the offer a newer refusal (new bytes, another folder) replaces the one that was seen.
            assertTrue(db.markUploadRefused("/a/f.txt", "2|2|${Long.MAX_VALUE}|parent_gone: /a/sub"))

            assertEquals(false, db.clearUploadRefusal("/a/f.txt", ifStamp = observed), "the stamp that was seen is gone: nothing is cleared")
            assertEquals(listOf("/a/f.txt"), db.pathsRefusedParentGone("/a/sub"), "the newer refusal stands")
            assertTrue(db.clearUploadRefusal("/a/f.txt", ifStamp = "2|2|${Long.MAX_VALUE}|parent_gone: /a/sub"), "the stamp still there is cleared")
            assertEquals(emptyList(), db.pathsRefusedParentGone("/a/sub"))
            db.upsertEntry(entry("/a/g.txt"))
            refuseParentGone(db, "/a/g.txt", "/a")
            assertTrue(db.clearUploadRefusal("/a/g.txt"), "without a stamp it clears whatever is there, as before")
        } finally {
            db.close()
        }
    }

}
