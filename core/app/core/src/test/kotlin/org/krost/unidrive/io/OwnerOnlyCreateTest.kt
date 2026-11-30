package org.krost.unidrive.io

import org.junit.Assume.assumeTrue
import org.krost.unidrive.testing.TestScratch
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OwnerOnlyCreateTest {
    private val dir = TestScratch.directory("owner-only-create")

    @Test
    fun `a file is created owner-only from the first byte on POSIX`() {
        val file = createOwnerOnlyFile(dir.resolve("posix"))
        assumeTrue("needs a POSIX file system", Files.getFileStore(file).supportsFileAttributeView("posix"))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
    }

    @Test
    fun `without modes the file is restricted after creation`() {
        var restricted = false
        val file =
            createOwnerOnlyFile(dir.resolve("acl"), restrict = {
                restricted = true
                OwnerOnly.Outcome.Changed
            }, posix = false)
        assertTrue(restricted)
        assertTrue(Files.exists(file))
    }

    @Test
    fun `a failed restriction refuses and removes the file`() {
        val file = dir.resolve("failed")
        assertFailsWith<IOException> {
            createOwnerOnlyFile(file, restrict = { OwnerOnly.Outcome.Failed("denied") }, posix = false)
        }
        assertFalse(Files.exists(file))
    }
}
