package org.krost.unidrive.hydration

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CloudItem
import org.krost.unidrive.engine.EngineCoreHost
import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import org.krost.unidrive.testing.TestScratch

/**
 * #265 E2: the mount operations run on the bare shared-core host — `MountEngine.over(EngineCoreHost)`, no
 * `SyncEngine` anywhere: a metadata lookup (the list question), a hydration download and a rename against
 * `FakeCloudProvider`. Lives here because `MountEngine` is this module's and the test edge
 * `:app:sync -> :app:hydration` is forbidden (mount-operation tests belong in :app:hydration).
 */
class MountCoreHostOperationsTest {
    private lateinit var base: Path
    private lateinit var db: StateDatabase
    private lateinit var provider: FakeCloudProvider

    private val content = "bytes the cloud holds".toByteArray()

    @BeforeTest
    fun setUp() {
        base = TestScratch.directory("ud-265-e2-mount")
        db = StateDatabase(base.resolve("state.db")).also { it.initialize() }
        provider = FakeCloudProvider()
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    @Test
    fun `mount operations run on a bare host`() =
        runTest {
            val host =
                EngineCoreHost(
                    provider = provider,
                    db = db,
                    cacheRoot = base.resolve("cache"),
                    cacheKey = "profile",
                    matchesGlob = { _, _ -> false },
                    acceptExcludePatterns = { it },
                )
            val mount = MountEngine.over(host)

            // Lists: the metadata question answers from the provider.
            provider.files["/cold.txt"] = content
            provider.deltaItems = listOf(remoteItem("/cold.txt"))
            db.upsertEntry(remoteRow("/cold.txt"))
            assertEquals("id-/cold.txt", mount.remoteItemOrNull("/cold.txt")?.id)

            // Hydrates: the row's bytes come down into the cache.
            val cache = mount.ensureHydrated("/cold.txt")
            assertContentEquals(content, Files.readAllBytes(cache))

            // Renames: a folder move repaths the rows below it.
            db.insertFolder("/f", "id-/f", Instant.now())
            db.upsertEntry(remoteRow("/f/a.txt"))
            provider.remoteFoldersExisting.addAll(listOf("/f"))

            mount.renameRemote("/f", "/g")

            assertEquals(listOf("/f" to "/g"), provider.movedPaths, "the rename reached the provider")
            assertNotNull(db.getEntry("/g/a.txt"), "the row below the folder moved with it")
            assertNull(db.getEntry("/f/a.txt"), "the old row is gone")
        }

    private fun remoteItem(
        path: String,
        isFolder: Boolean = false,
    ) = CloudItem(
        id = "id-$path",
        name = path.substringAfterLast("/"),
        path = path,
        size = if (isFolder) 0 else content.size.toLong(),
        isFolder = isFolder,
        modified = Instant.parse("2026-03-28T12:00:00Z"),
        created = Instant.parse("2026-03-28T10:00:00Z"),
        hash = if (isFolder) null else "hash-$path",
        mimeType = "application/octet-stream",
    )

    private fun remoteRow(path: String) =
        SyncEntry(
            path = path,
            remoteId = "id-$path",
            remoteHash = "hash-$path",
            remoteSize = content.size.toLong(),
            remoteModified = Instant.parse("2026-03-28T12:00:00Z"),
            localMtime = null,
            localSize = null,
            isFolder = false,
            isPinned = false,
            isHydrated = false,
            lastSynced = Instant.now(),
        )
}
