package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1167 review: both GLOBs of [ruleFileRows] start with `*` and cannot seek a path index, so the read
 * scanned every live row of the mount at every scan. If these tests are removed or loosened, that scan returns unseen.
 */
class RuleFileRowsPlanTest {
    private lateinit var dir: Path
    private lateinit var db: StateDatabase

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-1167-plan")
        db = StateDatabase(dir.resolve("state.db"))
        db.initialize()
    }

    @AfterTest
    fun tearDown() {
        db.close()
        dir.toFile().deleteRecursively()
    }

    private fun row(path: String) =
        SyncEntry(
            path = path, remoteId = "r$path", remoteHash = null, remoteSize = 0L, remoteModified = null,
            localMtime = 1L, localSize = 1L, isFolder = false, isPinned = false, isHydrated = false, lastSynced = Instant.now(),
        )

    private fun plan(): List<String> =
        db.readForReport("plan") { c ->
            c.createStatement().use { s ->
                s.executeQuery("EXPLAIN QUERY PLAN SELECT path, remote_id, pending_upload, is_hydrated FROM alive_entries WHERE ${ruleFileRowsPredicate(RULE_FILE_NAMES)}").use { rs ->
                    buildList { while (rs.next()) add(rs.getString("detail")) }
                }
            }
        }

    @Test
    fun `the rule file read searches the sparse rule file index and never scans the table`() {
        db.upsertEntry(row("/a/.unidrive.ignore"))
        val detail = plan().joinToString("; ")
        assertTrue("SEARCH" in detail && "idx_sync_entries_rule_files" in detail && "SCAN" !in detail, detail)
    }

    @Test
    fun `the rule file index holds only rule file rows`() {
        (1..200).forEach { db.upsertEntry(row("/d$it/file$it.txt")) }
        db.upsertEntry(row("/d1/.gitignore"))
        db.upsertEntry(row("/d2/.unidrive.ignore"))
        val indexed =
            db.readForReport("count") { c ->
                c.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM sync_entries INDEXED BY idx_sync_entries_rule_files WHERE status='EXISTS' AND ${ruleFileRowsPredicate(RULE_FILE_NAMES)}").use { it.next(); it.getInt(1) } }
            }
        assertEquals(2, indexed)
        assertEquals(setOf("/d1/.gitignore", "/d2/.unidrive.ignore"), db.ruleFileRows(RULE_FILE_NAMES).keys)
    }
}
