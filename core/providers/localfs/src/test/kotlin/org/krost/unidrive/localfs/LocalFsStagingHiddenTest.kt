package org.krost.unidrive.localfs

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.io.stagingSiblingName
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** #1171: the provider's own upload staging files are never part of what it lists. */
class LocalFsStagingHiddenTest {
    private val staging = "real.bin.0a1b2c3d.unidrive-tmp"

    @Test
    fun a_walk_while_a_staging_file_exists_does_not_list_it() =
        runTest {
            val root = TestScratch.directory("localfs-staging-walk")
            Files.writeString(root.resolve("real.bin"), "x")
            Files.writeString(root.resolve(staging), "in flight")
            val p = LocalFsProvider(root)
            p.authenticate()

            assertEquals(listOf("/real.bin"), p.delta(null).items.map { it.path })
        }

    @Test
    fun listChildren_and_getMetadata_do_not_report_a_staging_file() =
        runTest {
            val root = TestScratch.directory("localfs-staging-list")
            Files.writeString(root.resolve("real.bin"), "x")
            Files.writeString(root.resolve(staging), "in flight")
            val p = LocalFsProvider(root)
            p.authenticate()

            assertEquals(listOf("/real.bin"), p.listChildren("/").map { it.path })
            assertFailsWith<java.io.FileNotFoundException> { p.getMetadata("/$staging") }
        }

    @Test
    fun the_too_long_name_staging_form_is_not_listed_either() =
        runTest {
            val root = TestScratch.directory("localfs-staging-long")
            val name = stagingSiblingName("n".repeat(250), ".0a1b2c3d.unidrive-tmp")
            Files.writeString(root.resolve(name), "in flight")
            val p = LocalFsProvider(root)
            p.authenticate()

            assertTrue(name.startsWith(".ud-"))
            assertEquals(emptyList(), p.delta(null).items.map { it.path })
        }

    @Test
    fun a_user_file_with_a_similar_but_different_name_is_still_listed() =
        runTest {
            val root = TestScratch.directory("localfs-staging-lookalike")
            val names =
                listOf(
                    "a.bin.unidrive-tmp",
                    "a.bin.0a1b2c3.unidrive-tmp",
                    "a.bin.0A1B2C3D.unidrive-tmp",
                    "a.bin.0a1b2c3d.unidrive-tmp.bak",
                    "a.bin.0a1b2c3dg.unidrive-tmp",
                    ".unidrive-tmp",
                )
            names.forEach { Files.writeString(root.resolve(it), "mine") }
            val p = LocalFsProvider(root)
            p.authenticate()

            val expected = names.map { "/$it" }.sorted()
            assertEquals(expected, p.delta(null).items.map { it.path }.sorted())
            assertEquals(expected, p.listChildren("/").map { it.path }.sorted())
        }

    @Test
    fun an_upload_into_a_staging_shaped_name_is_refused_and_leaves_nothing_behind() =
        runTest {
            val root = TestScratch.directory("localfs-staging-upload-refused")
            val src = root.resolveSibling(root.fileName.toString() + "-src.bin")
            Files.writeString(src, "payload")
            val p = LocalFsProvider(root)
            p.authenticate()

            assertFailsWith<org.krost.unidrive.ProviderException> { p.upload(src, "/$staging", null, null, null) }
            assertTrue(Files.notExists(root.resolve(staging)))
            assertEquals(emptyList(), p.delta(null).items.map { it.path })
        }

    @Test
    fun a_rename_into_a_staging_shaped_name_is_refused_and_the_source_stays() =
        runTest {
            val root = TestScratch.directory("localfs-staging-move-refused")
            Files.writeString(root.resolve("a.bin"), "x")
            val p = LocalFsProvider(root)
            p.authenticate()

            assertFailsWith<org.krost.unidrive.ProviderException> { p.move("/a.bin", "/$staging") }
            assertTrue(Files.exists(root.resolve("a.bin")))
            assertTrue(Files.notExists(root.resolve(staging)))
            assertEquals(listOf("/a.bin"), p.delta(null).items.map { it.path })
        }

    @Test
    fun a_staging_shaped_symlink_is_reported_alike_by_delta_listChildren_and_getMetadata() =
        runTest {
            val root = TestScratch.directory("localfs-staging-symlink")
            Files.writeString(root.resolve("target.bin"), "x")
            val link = root.resolve(staging)
            try {
                Files.createSymbolicLink(link, root.resolve("target.bin"))
            } catch (_: UnsupportedOperationException) {
                return@runTest
            } catch (_: java.io.IOException) {
                return@runTest
            }
            val p = LocalFsProvider(root)
            p.authenticate()

            val expected = listOf("/target.bin", "/$staging").sorted()
            assertEquals(expected, p.delta(null).items.map { it.path }.sorted())
            assertEquals(expected, p.listChildren("/").map { it.path }.sorted())
            assertEquals("/$staging", p.getMetadata("/$staging").path)
        }
}
