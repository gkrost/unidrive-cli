package org.krost.unidrive.sync

import org.krost.unidrive.CloudItem
import org.krost.unidrive.sync.model.*
import org.krost.unidrive.testing.TestScratch
import java.time.Instant
import kotlin.test.*

/** #1426: the full-scan finalize's UD-225 recovery loop honours the download quarantine like the delta loop. */
class FullScanQuarantineGuardTest {
    private lateinit var db: StateDatabase
    private val t0 = Instant.parse("2026-01-01T00:00:00Z")

    @BeforeTest
    fun setUp() {
        db = StateDatabase(TestScratch.directory("unidrive-q1426-db").resolve("state.db"))
        db.initialize()
    }

    @AfterTest
    fun tearDown() = db.close()

    private fun row(path: String, quarantined: Boolean) =
        SyncEntry(
            path = path, remoteId = "id-$path", remoteHash = "h", remoteSize = 100,
            remoteModified = t0, localMtime = null, localSize = null, isFolder = false, isPinned = false,
            isHydrated = false, downloadQuarantined = quarantined, lastSynced = t0,
        )

    private fun item(path: String, hash: String = "h") =
        CloudItem("id-$path", path.substringAfterLast('/'), path, 100, false, t0, null, hash, null)

    private fun finalize(streamed: List<SyncAction>, vararg paths: String): List<SyncAction> =
        Reconciler(db, TestScratch.directory("unidrive-q1426-root"), ConflictPolicy.KEEP_BOTH)
            .finalizeStreaming(streamed, paths.associateWith { item(it) }, emptyMap<String, ChangeState>())

    private fun downloads(actions: List<SyncAction>, path: String) =
        actions.filterIsInstance<SyncAction.DownloadContent>().filter { it.path == path }

    @Test
    fun `the full-scan recovery loop does not re-plan a quarantined row`() {
        db.upsertEntry(row("/dead.txt", quarantined = true))
        val actions = finalize(emptyList(), "/dead.txt")
        assertTrue(downloads(actions, "/dead.txt").isEmpty(), "the quarantined row must not be re-planned by the full scan; got: $actions")
    }

    @Test
    fun `the full-scan plans a quarantined path when the remote item was delivered changed`() {
        db.upsertEntry(row("/dead.txt", quarantined = true))
        val reconciler = Reconciler(db, TestScratch.directory("unidrive-q1426-root"), ConflictPolicy.KEEP_BOTH)
        val page = mapOf("/dead.txt" to item("/dead.txt", hash = "h2"))
        val local = emptyMap<String, ChangeState>()
        val buffer = StreamingReconcileBuffer()
        val safe = buffer.classify(reconciler.resolveSlice(page, local, landedRemoteId = buffer::landedIdAt))
        val actions = reconciler.finalizeStreaming(safe + buffer.drainDeferred(), page, local, enumerationComplete = true)
        val planned = downloads(actions, "/dead.txt")
        assertEquals(1, planned.size, "the changed delivery is planned exactly once; got: $actions")
        assertEquals("h2", planned.single().remoteItem.hash)
    }

    /** A guard, not a red test: it passes on main too, and pins that the guard does not suppress a lifted row. */
    @Test
    fun `guard - the full-scan still plans a row once its quarantine is lifted`() {
        db.upsertEntry(row("/lifted.txt", quarantined = true))
        db.upsertEntry(row("/lifted.txt", quarantined = false))
        val actions = finalize(emptyList(), "/lifted.txt")
        assertEquals(1, downloads(actions, "/lifted.txt").size, "a lifted row is recovered; got: $actions")
    }

    @Test
    fun `the full-scan still recovers a non-quarantined missing row next to a quarantined one`() {
        db.upsertEntry(row("/dead.txt", quarantined = true))
        db.upsertEntry(row("/missing.txt", quarantined = false))
        val actions = finalize(emptyList(), "/dead.txt", "/missing.txt")
        assertEquals(1, downloads(actions, "/missing.txt").size, "got: $actions")
        assertTrue(downloads(actions, "/dead.txt").isEmpty(), "got: $actions")
    }
}
