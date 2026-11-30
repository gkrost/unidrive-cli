package org.krost.unidrive.xtra

import org.junit.Assume.assumeTrue
import org.krost.unidrive.io.OwnerOnly
import org.krost.unidrive.testing.TestScratch
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class XtraStagingOwnerOnlyTest {
    private val dir = TestScratch.directory("xtra-staging-owner-only")

    @Test
    fun `staging is refused and removed when the owner-only restriction fails`() {
        val staging = dir.resolve("refused.tmp")
        assertFailsWith<IOException> {
            createOwnerOnlyStagingFile(staging, restrict = { OwnerOnly.Outcome.Failed("acl change denied") }, posix = false)
        }
        assertFalse(Files.exists(staging), "an unrestricted staging file must not be left behind")
    }

    @Test
    fun `staging is refused when the file system cannot restrict at all`() {
        val staging = dir.resolve("unsupported.tmp")
        assertFailsWith<IOException> {
            createOwnerOnlyStagingFile(staging, restrict = { OwnerOnly.Outcome.Unsupported("no acls") }, posix = false)
        }
        assertFalse(Files.exists(staging))
    }

    @Test
    fun `staging is created rw------- on POSIX`() {
        val staging = dir.resolve("posix.tmp")
        createOwnerOnlyStagingFile(staging)
        assumeTrue("needs a POSIX file system", Files.getFileStore(staging).supportsFileAttributeView("posix"))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(staging))
    }
}
