package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CloudItem
import org.krost.unidrive.sync.model.ConflictPolicy
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #1319: a pass that applied remote deletes calls the engine's `afterRemoteDeletes` hook once, after the deletes were
 * sent — the daemon refreshes its quota snapshot there. A pass without remote deletes calls it never.
 */
class RemoteDeletesQuotaRefreshTest {
    private lateinit var syncRoot: Path
    private lateinit var db: StateDatabase
    private lateinit var provider: FakeCloudProvider

    @BeforeTest
    fun setUp() {
        syncRoot = TestScratch.directory("unidrive-remote-del-quota")
        db = StateDatabase(TestScratch.directory("unidrive-remote-del-quota-db").resolve("state.db"))
        db.initialize()
        provider = FakeCloudProvider()
    }

    @AfterTest
    fun tearDown() = db.close()

    private fun firstSyncEngine() =
        SyncEngine(provider = provider, db = db, syncRoot = syncRoot, conflictPolicy = ConflictPolicy.KEEP_BOTH, reporter = ProgressReporter.Silent)

    private fun engine(afterRemoteDeletes: suspend () -> Unit = {}) =
        SyncEngine(
            provider = provider,
            db = db,
            syncRoot = syncRoot,
            conflictPolicy = ConflictPolicy.KEEP_BOTH,
            reporter = ProgressReporter.Silent,
            syncDirection = SyncDirection.UPLOAD,
            propagateDeletes = true,
            afterRemoteDeletes = afterRemoteDeletes,
        )

    private fun item(
        path: String,
        isFolder: Boolean = false,
    ) = CloudItem(
        id = "id-$path",
        name = path.substringAfterLast("/"),
        path = path,
        size = if (isFolder) 0 else 100,
        isFolder = isFolder,
        modified = Instant.parse("2026-03-28T12:00:00Z"),
        created = Instant.parse("2026-03-28T10:00:00Z"),
        hash = if (isFolder) null else "hash-$path",
        mimeType = "application/octet-stream",
    )

    /** [files] under /d on both sides and tracked; nothing else changed. */
    private suspend fun trackedLocally(files: List<String>) {
        files.forEach { provider.files[it] = ByteArray(100) }
        provider.deltaItems = listOf(item("/d", isFolder = true)) + files.map { item(it) }
        provider.deltaCursor = "c1"
        firstSyncEngine().syncOnce()
        files.forEach { assertTrue(Files.exists(syncRoot.resolve(it.trimStart('/')))) }
    }

    /** [trackedLocally], then the local copies removed: the next upload-only pass plans a remote delete for each. */
    private suspend fun trackedThenDeletedLocally(files: List<String>) {
        trackedLocally(files)
        Files.walk(syncRoot.resolve("d")).use { s -> s.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        provider.deltaItems = emptyList()
        provider.deltaCursor = "c2"
        provider.deletedPaths.clear()
    }

    @Test
    fun `a pass that applied remote deletes calls the quota refresh once after the deletes were sent`() =
        runTest {
            val files = listOf("/d/a.txt", "/d/b.txt", "/d/c.txt")
            trackedThenDeletedLocally(files)
            val calls = mutableListOf<Int>()

            engine { calls += if (provider.deletedPaths.containsAll(files)) 1 else 0 }.syncOnce(forceDelete = true)

            assertEquals(listOf(1), calls, "one call, made when every delete had been sent")
            assertTrue(provider.deletedPaths.containsAll(files), "the cloud holds none of the files any more")
        }

    // #1319: the deletes a stopped pass sent changed the account's usage all the same — the hook fires from the
    // pass's stop path too (a cancelled pass fires nothing).
    @Test
    fun `a pass that sent deletes and then stopped still calls the quota refresh`() =
        runTest {
            val files = listOf("/d/a.txt", "/d/b.txt", "/d/c.txt")
            trackedThenDeletedLocally(files)
            provider.deleteThrowByPath["/d/b.txt"] = org.krost.unidrive.AuthenticationException("token expired")
            val calls = mutableListOf<Int>()

            val failure =
                kotlin.test.assertFailsWith<org.krost.unidrive.AuthenticationException> {
                    engine { calls += 1 }.syncOnce(forceDelete = true)
                }

            assertEquals("token expired", failure.message, "the auth failure stops the pass")
            assertEquals(listOf(1), calls, "one call, made after the deletes that were sent")
            assertEquals(listOf("/d/a.txt"), provider.deletedPaths, "the first delete had reached the cloud")
        }

    @Test
    fun `a pass without remote deletes makes no quota call`() =
        runTest {
            trackedLocally(listOf("/d/a.txt"))
            val calls = mutableListOf<Int>()

            engine { calls += provider.deletedPaths.size }.syncOnce()

            assertEquals(emptyList(), calls, "nothing changed remotely: no refresh")
        }
}
