package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CloudItem
import org.krost.unidrive.ProviderException
import org.krost.unidrive.sync.model.ConflictPolicy
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pass 1 deletes the remote files of a pass in one DeleteObjects-style call per run on a provider that declares BatchDelete,
 * instead of one round trip each (the S3 cleanup of 323 files was 323 sequential requests). Each invariant has its own test.
 */
class BatchedRemoteDeletesTest {
    private lateinit var syncRoot: Path
    private lateinit var db: StateDatabase
    private lateinit var provider: FakeCloudProvider

    @BeforeTest
    fun setUp() {
        syncRoot = TestScratch.directory("unidrive-batched-del")
        db = StateDatabase(TestScratch.directory("unidrive-batched-del-db").resolve("state.db"))
        db.initialize()
        provider = FakeCloudProvider()
    }

    @AfterTest
    fun tearDown() = db.close()

    private fun engine() =
        SyncEngine(
            provider = provider,
            db = db,
            syncRoot = syncRoot,
            conflictPolicy = ConflictPolicy.KEEP_BOTH,
            reporter = ProgressReporter.Silent,
            syncDirection = SyncDirection.UPLOAD,
            propagateDeletes = true,
        )

    private fun firstSyncEngine() = SyncEngine(provider = provider, db = db, syncRoot = syncRoot, conflictPolicy = ConflictPolicy.KEEP_BOTH, reporter = ProgressReporter.Silent)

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

    /** [files] under /d on both sides and tracked, then removed locally: the next upload-only pass plans a remote delete for each. */
    private suspend fun trackedThenDeletedLocally(files: List<String>) {
        files.forEach { provider.files[it] = ByteArray(100) }
        provider.deltaItems = listOf(item("/d", isFolder = true)) + files.map { item(it) }
        provider.deltaCursor = "c1"
        firstSyncEngine().syncOnce()
        files.forEach { assertTrue(Files.exists(syncRoot.resolve(it.trimStart('/')))) }
        Files.walk(syncRoot.resolve("d")).use { s -> s.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        provider.deltaItems = emptyList()
        provider.deltaCursor = "c2"
        provider.deleteByIdCalls.clear()
        provider.deleteManyBatches.clear()
        provider.deletedPaths.clear()
    }

    private val many = (0 until 250).map { "/d/f%03d.txt".format(it) }

    @Test
    fun `a run of file deletes goes to the provider in batches of at most 100`() =
        runTest {
            provider.batchDelete = true
            trackedThenDeletedLocally(many)
            engine().syncOnce(forceDelete = true)
            val files = provider.deleteManyBatches.flatten().map { it.second }.toSet()
            assertEquals(many.toSet(), files, "every file delete goes through deleteMany")
            assertTrue(provider.deleteManyBatches.all { it.size <= BatchedRemoteDeletes.MAX_RUN }, "batches: ${provider.deleteManyBatches.map { it.size }}")
            assertTrue(provider.deleteManyBatches.size <= 3, "250 files take 3 calls, not one per file: ${provider.deleteManyBatches.size}")
            assertTrue(provider.deletedPaths.containsAll(many), "the cloud holds none of them any more")
        }

    @Test
    fun `a provider without BatchDelete deletes file by file as before`() =
        runTest {
            provider.batchDelete = false
            trackedThenDeletedLocally(many.take(5))
            engine().syncOnce(forceDelete = true)
            assertTrue(provider.deleteManyBatches.isEmpty(), "no batch without the capability")
            assertEquals(many.take(5).toSet(), provider.deleteByIdCalls.map { it.second }.filter { it.startsWith("/d/f") }.toSet())
        }

    @Test
    fun `a file the batch could not delete fails alone and keeps its row, the others are tombstoned`() =
        runTest {
            provider.batchDelete = true
            val files = many.take(6)
            trackedThenDeletedLocally(files)
            provider.deleteThrowByPath["/d/f003.txt"] = ProviderException("S3 refused this key")
            engine().syncOnce(forceDelete = true)
            val rows = files.associateWith { db.getEntry(it) }
            for ((path, row) in rows) {
                if (path == "/d/f003.txt") {
                    assertNotNull(row, "the refused file keeps its row so the next pass plans the delete again")
                    assertEquals(org.krost.unidrive.sync.model.EntryStatus.EXISTS, row.status)
                } else {
                    assertTrue(row == null || row.status == org.krost.unidrive.sync.model.EntryStatus.TRASHED, "$path is settled: $row")
                }
            }
        }

    @Test
    fun `folders are never part of a batch and keep their own delete`() =
        runTest {
            provider.batchDelete = true
            trackedThenDeletedLocally(many.take(4))
            engine().syncOnce(forceDelete = true)
            val batched = provider.deleteManyBatches.flatten().map { it.second }
            assertTrue(batched.none { it == "/d" }, "the folder /d is not in a batch: $batched")
            assertTrue(provider.deleteByIdCalls.any { it.second == "/d" }, "the folder is deleted by its own call: ${provider.deleteByIdCalls}")
        }

    @Test
    fun `a single file delete does not wait for a batch`() =
        runTest {
            provider.batchDelete = true
            trackedThenDeletedLocally(many.take(1))
            engine().syncOnce(forceDelete = true)
            assertTrue(provider.deleteManyBatches.isEmpty(), "one file is the single delete: ${provider.deleteManyBatches}")
            assertTrue(provider.deleteByIdCalls.any { it.second == "/d/f000.txt" })
        }

    @Test
    fun `a file the batch reports as already gone is settled like a single delete that finds it gone`() =
        runTest {
            provider.batchDelete = true
            val files = many.take(4)
            trackedThenDeletedLocally(files)
            provider.deleteThrowByPath["/d/f001.txt"] = org.krost.unidrive.RemoteItemNotFoundException("Item not found: /d/f001.txt")
            engine().syncOnce(forceDelete = true)
            for (path in files) {
                val row = db.getEntry(path)
                assertTrue(row == null || row.status == org.krost.unidrive.sync.model.EntryStatus.TRASHED, "$path is settled: $row")
            }
        }
}
