package org.krost.unidrive.cli

import org.junit.Assume.assumeFalse
import org.krost.unidrive.io.Os
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The helper path is trusted like the engine binary (#1044): POSIX refuses a helper others can replace. */
class UnlockHelperTrustTest {
    private val dir: Path = TestScratch.directory("unlock-helper-trust")

    private fun helperIn(
        folderMode: String,
        fileMode: String,
    ): Path {
        assumeFalse(Os.isWindows())
        val folder = Files.createDirectory(dir.resolve("f${System.nanoTime()}"))
        val file = Files.writeString(folder.resolve("helper"), "x")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(fileMode))
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(folderMode))
        return file
    }

    @Test
    fun `a group-writable helper is refused with helper_untrusted`() {
        val helper = helperIn("rwx------", "rwxrwx---")
        assertEquals(UnlockHelper.Result.Hard("helper_untrusted"), UnlockHelper.checkConfigured(helper))
    }

    @Test
    fun `a helper in a world-writable folder is refused with helper_untrusted`() {
        val helper = helperIn("rwxrwxrwx", "rwx------")
        assertEquals(UnlockHelper.Result.Hard("helper_untrusted"), UnlockHelper.checkConfigured(helper))
        assertTrue(UnlockHelperTrust.problem(helper)!!.contains("others"))
    }

    @Test
    fun `an owner-only helper in an owner-only folder passes`() {
        val helper = helperIn("rwx------", "rwx------")
        assertNull(UnlockHelper.checkConfigured(helper))
    }

    @Test
    fun `a world-readable but not writable helper passes, as an installed one is`() {
        val helper = helperIn("rwxr-xr-x", "rwxr-xr-x")
        assertNull(UnlockHelper.checkConfigured(helper))
    }

    @Test
    fun `a root-owned helper in a root-owned folder is accepted`() {
        assumeFalse(Os.isWindows())
        val sh = Path.of("/bin/sh")
        assumeFalse(!Files.isRegularFile(sh))
        assertNull(UnlockHelperTrust.problem(sh))
        assertNull(UnlockHelper.checkConfigured(sh))
    }

    @Test
    fun `a helper reached through a symlink is judged by its target and its folder`() {
        val target = helperIn("rwx------", "rwxrwx---")
        val link = Files.createSymbolicLink(Files.createDirectory(dir.resolve("l${System.nanoTime()}")).resolve("link"), target)
        assertEquals(UnlockHelper.Result.Hard("helper_untrusted"), UnlockHelper.checkConfigured(link))
    }

    @Test
    fun `the refusal names the code and what is wrong`() {
        val helper = helperIn("rwx------", "rwxrwx---")
        val detail = UnlockHelperTrust.problem(helper)!!
        assertTrue(detail.contains(helper.toString()) && detail.contains("group"), detail)
    }

    @Test
    fun `an owner other than root or the current user is not accepted`() {
        assertTrue(UnlockHelperTrust.ownerAccepted(0, 1000))
        assertTrue(UnlockHelperTrust.ownerAccepted(1000, 1000))
        assertFalse(UnlockHelperTrust.ownerAccepted(1001, 1000))
    }
}
