package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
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
 * gkrost/unidrive-cli#575: against a provider that declares ImplicitFolders (S3), a folder that gets a file in the same pass is
 * not created (no marker object), a folder that stays empty is, and a folder whose file is deleted later is kept. One test per
 * invariant: the request count, the empty folder, the failed upload, the state rows and the emptied folder.
 */
class ImplicitFoldersTest {
    private lateinit var syncRoot: Path
    private lateinit var db: StateDatabase
    private lateinit var provider: FakeCloudProvider
    private lateinit var engine: SyncEngine

    @BeforeTest
    fun setUp() {
        syncRoot = TestScratch.directory("ud-575-root")
        db = StateDatabase(TestScratch.directory("ud-575-db").resolve("state.db"))
        db.initialize()
        provider = FakeCloudProvider().also { it.implicitFolders = true }
        engine = SyncEngine(provider = provider, db = db, syncRoot = syncRoot, conflictPolicy = ConflictPolicy.KEEP_BOTH, reporter = ProgressReporter.Silent)
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    private fun write(relative: String) {
        val file = syncRoot.resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, "bytes of $relative")
    }

    @Test
    fun `uploading a b c txt writes no folder object for a or a b`() =
        runTest {
            write("a/b/c.txt")

            engine.syncOnce()

            assertEquals(listOf("/a/b/c.txt"), provider.uploadedPaths.toList(), "the file went up")
            assertEquals(emptyList(), provider.createdFolders.toList(), "no folder object for a folder that holds a file")
        }

    @Test
    fun `a folder implied by its upload still gets a state row, so the next pass does not read it as new`() =
        runTest {
            write("a/b/c.txt")

            engine.syncOnce()

            for (folder in listOf("/a", "/a/b")) {
                val row = assertNotNull(db.getEntry(folder), "row of $folder")
                assertTrue(row.isFolder, "$folder is a folder row")
                assertTrue(!row.remoteId.isNullOrEmpty(), "$folder carries the remote id of the provider")
            }
        }

    @Test
    fun `an empty folder the user made is still created`() =
        runTest {
            write("a/b/c.txt")
            Files.createDirectories(syncRoot.resolve("empty"))
            Files.createDirectories(syncRoot.resolve("a/also-empty"))

            engine.syncOnce()

            assertEquals(setOf("/empty", "/a/also-empty"), provider.createdFolders.toSet(), "only the folders that hold nothing")
            assertTrue(!db.getEntry("/empty")?.remoteId.isNullOrEmpty(), "and their rows carry the id of the created folder")
        }

    @Test
    fun `a folder whose upload failed is created at the end of the pass, not left invisible`() =
        runTest {
            write("a/c.txt")
            provider.uploadFailCount = 100

            engine.syncOnce()

            assertEquals(listOf("/a"), provider.createdFolders.toList(), "no file reached the folder, so it is created")
            assertTrue(!db.getEntry("/a")?.remoteId.isNullOrEmpty(), "and it has its row")
        }

    @Test
    fun `a folder emptied by deleting its last file stays as a folder object`() =
        runTest {
            write("a/c.txt")
            engine.syncOnce()
            assertEquals(emptyList(), provider.createdFolders.toList(), "set-up: the first pass made no folder object")

            Files.delete(syncRoot.resolve("a/c.txt"))
            engine.syncOnce()

            assertEquals(listOf("/a"), provider.createdFolders.toList(), "the folder is still there locally, so it keeps an object")
            assertTrue(Files.isDirectory(syncRoot.resolve("a")), "and the local folder was not touched")
        }

    @Test
    fun `a provider without implicit folders creates every folder as before`() =
        runTest {
            provider.implicitFolders = false
            write("a/b/c.txt")

            engine.syncOnce()

            assertEquals(setOf("/a", "/a/b"), provider.createdFolders.toSet())
        }
}
