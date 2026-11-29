package org.krost.unidrive.xtra

import org.krost.unidrive.io.OwnerOnlyAtomicWrite
import org.krost.unidrive.testing.TestScratch
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * #1066 review: the publish of a key file or key export on a file system without hard links (FAT, exFAT, some shares).
 * A file that lands at the target after the staged file was written must be refused, not replaced; this needs no
 * link-less volume, the placeholder step is the same on every file system.
 */
class XtraPublishByMoveTest {
    private val dir = TestScratch.directory("xtra-publish-by-move")

    @Test
    fun `a file that lands at the target after the staged file was written is refused and left unchanged`() {
        val staged = dir.resolve("xtra-sym.key.new-staged")
        OwnerOnlyAtomicWrite.replace(staged, "this run's key".toByteArray())
        val target = dir.resolve("xtra-sym.key")
        Files.writeString(target, "the other run's key")

        assertFailsWith<FileAlreadyExistsException> { publishByMove(staged, target) }

        assertEquals("the other run's key", Files.readString(target))
    }

    @Test
    fun `a free target gets the staged bytes, owner-only where the file system has POSIX permissions`() {
        val staged = dir.resolve("xtra-age-identity.txt.new-staged")
        OwnerOnlyAtomicWrite.replace(staged, "the identity".toByteArray())
        val target = dir.resolve("xtra-age-identity.txt")

        publishByMove(staged, target)

        assertContentEquals("the identity".toByteArray(), Files.readAllBytes(target))
        assertFalse(Files.exists(staged), "the staged file became the target")
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(target))
        }
    }
}
