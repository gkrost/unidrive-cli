package org.krost.unidrive.localfs

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertTrue

/** #1560: a staging file that no upload in flight owns (its engine was killed mid-upload) is removed by the provider. */
class LocalFsStaleStagingSweepTest {
    // Far past the sweep threshold, without waiting: the orphan of a kill that happened two hours ago.
    private fun writeStale(
        root: java.nio.file.Path,
        name: String,
    ): java.nio.file.Path {
        val p = root.resolve(name)
        Files.writeString(p, "abandoned")
        Files.setLastModifiedTime(p, FileTime.fromMillis(System.currentTimeMillis() - 2 * 60 * 60 * 1000))
        return p
    }

    private fun sourceOf(root: java.nio.file.Path): java.nio.file.Path {
        val src = root.resolveSibling(root.fileName.toString() + "-src.bin")
        Files.writeString(src, "payload")
        return src
    }

    @Test
    fun an_upload_of_the_same_name_removes_a_stale_staging_sibling() =
        runTest {
            val root = TestScratch.directory("localfs-sweep-upload")
            val src = sourceOf(root)
            val orphan = writeStale(root, "real.bin.0a1b2c3d.unidrive-tmp")
            val p = LocalFsProvider(root)
            p.authenticate()

            p.upload(src, "/real.bin", null, null, null)

            assertTrue(Files.exists(root.resolve("real.bin")))
            assertTrue(Files.notExists(orphan), "the stale staging sibling of the uploaded name is removed")
        }

    @Test
    fun the_next_start_removes_a_stale_staging_file_in_a_subfolder_of_the_root() =
        runTest {
            val root = TestScratch.directory("localfs-sweep-start")
            val sub = Files.createDirectories(root.resolve("sub"))
            val orphan = writeStale(sub, "old.bin.deadbeef.unidrive-tmp")

            val p = LocalFsProvider(root)
            p.authenticate()

            assertTrue(Files.notExists(orphan), "the next start removes a stale staging file below the root")
        }

    @Test
    fun a_staging_file_a_live_upload_may_still_be_writing_is_never_removed() =
        runTest {
            val root = TestScratch.directory("localfs-sweep-bound")
            val src = sourceOf(root)
            val live = root.resolve("real.bin.99ff88aa.unidrive-tmp")
            Files.writeString(live, "half written")
            // Another engine process may hold this open and write to it: its mtime is fresh, like every
            // write of a live upload makes it. The start and the upload of the same name both sweep here.
            Files.newOutputStream(live, StandardOpenOption.WRITE, StandardOpenOption.APPEND).use { out ->
                out.write('x'.code)
                val p = LocalFsProvider(root)
                p.authenticate()
                p.upload(src, "/real.bin", null, null, null)
                assertTrue(Files.exists(root.resolve("real.bin")))
                assertTrue(Files.exists(live), "a staging file a live writer may still be writing is never removed")
            }
        }

    @Test
    fun a_bare_unidrive_tmp_name_is_not_a_staging_name_and_is_never_swept() =
        runTest {
            val root = TestScratch.directory("localfs-sweep-bare")
            val src = sourceOf(root)
            val bare = writeStale(root, "x.unidrive-tmp")
            val tailless = writeStale(root, "a.bin.0a1b2c3d.unidrive-tmp.bak")
            val p = LocalFsProvider(root)
            p.authenticate()

            p.upload(src, "/other.bin", null, null, null)

            assertTrue(Files.exists(bare), "a bare x.unidrive-tmp is the user's file, not the provider's staging")
            assertTrue(Files.exists(tailless), "a name that merely contains the suffix is the user's file, not staging")
        }
}
