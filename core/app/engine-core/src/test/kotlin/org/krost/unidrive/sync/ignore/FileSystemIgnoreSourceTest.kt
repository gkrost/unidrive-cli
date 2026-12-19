package org.krost.unidrive.sync.ignore

import org.junit.Assume
import org.krost.unidrive.io.WindowsPathPresence
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/** Rule files on a real file system, in a temp directory. */
class FileSystemIgnoreSourceTest {
    private val root: Path = TestScratch.directory("ignore-fs-source")

    @AfterTest
    fun cleanup() {
        root.toFile().deleteRecursively()
    }

    private fun write(
        rel: String,
        text: String,
        modified: Long? = null,
    ) {
        val p = root.resolve(rel)
        p.parent.createDirectories()
        p.writeText(text)
        if (modified != null) Files.setLastModifiedTime(p, FileTime.fromMillis(modified))
    }

    @Test
    fun probesStampsAndReads() {
        write("a/.unidrive.ignore", "*.log\n")
        val src = FileSystemIgnoreSource(root)
        val probe = src.probe("a/.unidrive.ignore")
        assertIs<RuleFileProbe.Present>(probe)
        assertEquals(6L, probe.size)
        assertEquals("*.log\n", String(src.read("a/.unidrive.ignore", 1024)!!, Charsets.UTF_8))
        assertNull(src.read("a/.unidrive.ignore", 3), "over the cap")
        assertEquals(RuleFileProbe.Absent, src.probe("b/.unidrive.ignore"))
        assertEquals(RuleFileProbe.Absent, src.probe("a/.unidrive.ignore/.unidrive.ignore"), "below a file")
    }

    @Test
    fun aDirectoryWithTheRuleFileNameIsNoRuleFile() {
        root.resolve("a/.unidrive.ignore").createDirectories()
        assertEquals(RuleFileProbe.Absent, FileSystemIgnoreSource(root).probe("a/.unidrive.ignore"))
    }

    @Test
    fun aSymbolicLinkIsNotFollowed() {
        write("target.txt", "*\n")
        val link = root.resolve("a/.unidrive.ignore")
        link.parent.createDirectories()
        try {
            Files.createSymbolicLink(link, root.resolve("target.txt"))
        } catch (e: IOException) {
            Assume.assumeTrue("symbolic links need privileges here: ${e.message}", false)
        } catch (e: UnsupportedOperationException) {
            Assume.assumeTrue("no symbolic links here: ${e.message}", false)
        }
        assertIs<RuleFileProbe.NotFollowed>(FileSystemIgnoreSource(root).probe("a/.unidrive.ignore"))
    }

    @Test
    fun aRuleFileReachedThroughALinkedDirectoryOutsideTheRootIsNotFollowed() {
        val outside = TestScratch.directory("ignore-fs-outside")
        try {
            outside.resolve(".unidrive.ignore").writeText("*\n")
            try {
                Files.createSymbolicLink(root.resolve("link"), outside)
            } catch (e: IOException) {
                Assume.assumeTrue("symbolic links need privileges here: ${e.message}", false)
            } catch (e: UnsupportedOperationException) {
                Assume.assumeTrue("no symbolic links here: ${e.message}", false)
            }
            val probe = FileSystemIgnoreSource(root).probe("link/.unidrive.ignore")
            assertIs<RuleFileProbe.NotFollowed>(probe)
        } finally {
            outside.toFile().deleteRecursively()
        }
    }

    // gkrost/universal-drive-core#1172: the status poll probes every cached folder's rule files each scan. On Windows the
    // folder's ACL read (Files.isExecutable: GetFileSecurity twice and an AccessCheck) cost about 1 ms a folder on NTFS
    // and about 100 ms over SMB; a name that is not there is told apart from a denied one without it.
    @Test
    fun anAbsentRuleFileInAFolderIsAnsweredWithoutReadingTheFolderAcl() {
        Assume.assumeTrue("Windows", File.separatorChar == '\\')
        root.resolve("a").createDirectories()
        val src = FileSystemIgnoreSource(root)
        var aclReads = 0
        src.searchabilityAsked = { aclReads++ }
        repeat(50) { assertEquals(RuleFileProbe.Absent, src.probe("a/.unidrive.ignore")) }
        assertEquals(RuleFileProbe.Absent, src.probe("no/such/.unidrive.ignore"))
        assertEquals(0, aclReads, "the folder's ACL was read for a rule file that is not there")
    }

    // The case the ACL read exists for stays: a rule file that cannot be told from absent is held back, not dropped.
    @Test
    fun aRuleFileInAFolderThatMayNotBeReadIsUnreadableNotAbsent() {
        Assume.assumeTrue("Windows", File.separatorChar == '\\')
        write("locked/.unidrive.ignore", "*\n")
        val file = root.resolve("locked/.unidrive.ignore")
        // The owner may read neither the file's attributes nor the folder's listing (which would grant them too).
        val restores =
            listOf(file to listOf(AclEntryPermission.READ_DATA, AclEntryPermission.READ_ATTRIBUTES), file.parent to listOf(AclEntryPermission.READ_DATA))
                .map { (path, denied) ->
                    val view = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
                    Assume.assumeTrue("an ACL view", view != null)
                    val original = view.acl
                    val deny = AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(view.owner).setPermissions(denied.toSet()).build()
                    view.acl = listOf(deny) + original
                    ({ view.acl = original })
                }
        try {
            Assume.assumeTrue("the deny denies here", runCatching { Files.readAttributes(file, "basic:size") }.isFailure)
            assertIs<RuleFileProbe.Unreadable>(FileSystemIgnoreSource(root).probe("locked/.unidrive.ignore"))
        } finally {
            restores.asReversed().forEach { it() } // the folder first: the file's own restore reads its attributes
        }
    }

    // #1172: Windows could not be asked (no native access). The probe falls back to the folder's search check, as before.
    @Test
    fun anUnaskedPresenceFallsBackToTheFolderSearchCheck() {
        root.resolve("a").createDirectories()
        val src = FileSystemIgnoreSource(root)
        src.presence = { WindowsPathPresence.Answer.UNASKED }
        val asked = mutableListOf<Path>()
        src.searchabilityAsked = { asked.add(it) }
        assertEquals(RuleFileProbe.Absent, src.probe("a/.unidrive.ignore"))
        assertEquals(listOf(root.resolve("a")), asked)
    }

    // The fallback keeps the hold-back: a rule file in a folder that may not be searched is unreadable, not absent.
    @Test
    fun anUnaskedPresenceStillHoldsBackARuleFileInAnUnsearchableFolder() {
        write("locked/.unidrive.ignore", "*\n")
        val folder = root.resolve("locked")
        Assume.assumeTrue("POSIX permissions", Files.getFileAttributeView(folder, PosixFileAttributeView::class.java) != null)
        val original = Files.getPosixFilePermissions(folder)
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rw-------"))
        try {
            Assume.assumeFalse("root searches every folder", folder.toFile().canExecute())
            val src = FileSystemIgnoreSource(root)
            src.presence = { WindowsPathPresence.Answer.UNASKED }
            assertIs<RuleFileProbe.Unreadable>(src.probe("locked/.unidrive.ignore"))
        } finally {
            Files.setPosixFilePermissions(folder, original)
        }
    }

    // An error Windows answers other than "not found" leaves the verdict to the attribute read, without the search check.
    @Test
    fun anOtherPresenceAnswerLeavesTheVerdictToTheAttributeRead() {
        write("a/.unidrive.ignore", "*\n")
        root.resolve("b").createDirectories()
        val src = FileSystemIgnoreSource(root)
        src.presence = { WindowsPathPresence.Answer.OTHER }
        var searchChecks = 0
        src.searchabilityAsked = { searchChecks++ }
        assertIs<RuleFileProbe.Present>(src.probe("a/.unidrive.ignore"))
        assertEquals(RuleFileProbe.Absent, src.probe("b/.unidrive.ignore"), "the attribute read finds nothing there")
        assertEquals(0, searchChecks)
    }

    // "Not found" is trusted: no further call for a rule file Windows says is not there.
    @Test
    fun anAbsentPresenceAnswerIsAbsentWithoutTheSearchCheck() {
        root.resolve("a").createDirectories()
        val src = FileSystemIgnoreSource(root)
        src.presence = { WindowsPathPresence.Answer.ABSENT }
        var searchChecks = 0
        src.searchabilityAsked = { searchChecks++ }
        assertEquals(RuleFileProbe.Absent, src.probe("a/.unidrive.ignore"))
        assertEquals(0, searchChecks)
    }

    @Test
    fun aTreeOnDiskSeesEditsAndRemovalsAtTheNextScan() {
        write(".unidrive.ignore", "build/\n", modified = 1_000_000)
        write("p/.unidrive.ignore", "*.tmp\n", modified = 1_000_000)
        val tree = IgnoreTree(FileSystemIgnoreSource(root))
        assertTrue(tree.isIgnored("p/build/out.jar"))
        assertTrue(tree.isIgnored("p/x.tmp"))
        assertTrue(tree.isIgnored("p/.git/HEAD"))

        write("p/.unidrive.ignore", "*.bak\n!.git\n", modified = 2_000_000)
        Files.delete(root.resolve(".unidrive.ignore"))
        tree.revalidate()
        assertFalse(tree.isIgnored("p/build/out.jar"), "the removed file no longer applies")
        assertTrue(tree.isIgnored("p/x.tmp"), "the content default is back for *.tmp")
        assertTrue(tree.isIgnored("p/x.bak"))
        assertFalse(tree.isIgnored("p/.git/HEAD"))
        assertEquals("p/.unidrive.ignore", tree.explain("p/x.bak").rule?.source)
    }
}
