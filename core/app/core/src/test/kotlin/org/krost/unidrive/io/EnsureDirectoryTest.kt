package org.krost.unidrive.io

import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EnsureDirectoryTest {
    @Test
    fun `an existing directory is not created again`() {
        val dir = TestScratch.directory("ensure-directory-existing")
        val created = mutableListOf<Path>()

        ensureDirectory(dir) { created.add(it) }

        assertEquals(emptyList(), created)
    }

    @Test
    fun `a missing directory is created`() {
        val dir = TestScratch.directory("ensure-directory-missing").resolve("a/b")

        ensureDirectory(dir)

        assertTrue(Files.isDirectory(dir))
    }
}
