package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CloudItem
import org.krost.unidrive.SharedItemReadOnlyException
import org.krost.unidrive.sync.model.ConflictPolicy
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/universal-drive-core#1588, the mirror's side: a local edit of a file whose row carries a stored `shared:` id is
 * refused by the provider (`shared_item_read_only`, before any request). The pass keeps the local file, keeps the row and its id
 * (a shared row is never deleted), records the refusal with its token and does not offer the unchanged file again.
 */
class SharedItemReadOnlyMirrorTest {
    private lateinit var syncRoot: Path
    private lateinit var provider: FakeCloudProvider
    private lateinit var db: StateDatabase

    private val sharedId = "shared:b%21drive:01ITEM"

    @BeforeTest
    fun setUp() {
        syncRoot = TestScratch.directory("unidrive-shared-ro-mirror")
        provider = FakeCloudProvider()
        db = StateDatabase(TestScratch.directory("unidrive-shared-ro-mirror-db").resolve("state.db"))
        db.initialize()
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    @Test
    fun `a local edit of a stored shared row is refused once, keeps the file and the row, and is not offered again`() =
        runTest {
            provider.deltaItems = listOf(sharedItem("/Shared/f.txt"))
            provider.files["/Shared/f.txt"] = "old".toByteArray()
            engine().syncOnce()
            assertEquals(sharedId, assertNotNull(db.getEntry("/Shared/f.txt")).remoteId)

            val local = syncRoot.resolve("Shared/f.txt")
            Files.writeString(local, "edited locally")
            provider.uploadThrowByPath["/Shared/f.txt"] = SharedItemReadOnlyException()
            engine().syncOnce()

            assertEquals(1, provider.uploadAttempts.size)
            val refusal = assertNotNull(db.uploadRefusal("/Shared/f.txt"))
            assertEquals("shared_item_read_only", refusal.substringAfterLast('|'), "the refusal is recorded with its token: $refusal")
            assertEquals("edited locally", Files.readString(local), "the local file stays in place")
            assertEquals(sharedId, assertNotNull(db.getEntry("/Shared/f.txt")).remoteId, "the shared row is kept")

            engine().syncOnce()
            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size, "reported once per path: the unchanged file is not offered on every pass")
            assertEquals("edited locally", Files.readString(local))
            assertTrue(provider.deletedPaths.isEmpty(), "a shared row is never deleted")
        }

    private fun engine(): SyncEngine =
        SyncEngine(
            provider = provider,
            db = db,
            syncRoot = syncRoot,
            conflictPolicy = ConflictPolicy.KEEP_BOTH,
            reporter = ProgressReporter.Silent,
        )

    private fun sharedItem(path: String): CloudItem =
        CloudItem(
            id = sharedId,
            name = path.substringAfterLast("/"),
            path = path,
            size = 3,
            isFolder = false,
            modified = null,
            created = null,
            hash = null,
            mimeType = null,
        )
}
