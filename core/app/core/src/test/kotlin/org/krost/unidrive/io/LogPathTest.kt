package org.krost.unidrive.io

import org.junit.Assume.assumeTrue
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogPathTest {
    private val scratch = TestScratch.directory("log-path")
    // LogPath.KEY_BYTES is private; a change to the key's length must update this test on purpose.
    private val expectedKeySize = 32
    private val twelveHex = Regex("[0-9a-f]{12}")

    private fun expectedUnder(
        key: ByteArray,
        path: String,
    ): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        return mac.doFinal(path.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(12)
    }

    @AfterTest
    fun resetKey() = LogPath.reset()

    private fun install(name: String) = scratch.resolve(name).also { Files.createDirectories(it) }

    @Test
    fun `the same path hashes the same within one install`() {
        LogPath.use(install("a"))
        val first = LogPath.of("/Docs/report.pdf")
        assertEquals(first, LogPath.of("/Docs/report.pdf"))
        assertNotEquals(first, LogPath.of("/Docs/other.pdf"))
        assertTrue(twelveHex.matches(first), first)
    }

    @Test
    fun `two installs hash differently`() {
        LogPath.use(install("one"))
        val one = LogPath.of("/Docs/report.pdf")
        LogPath.use(install("two"))
        assertNotEquals(one, LogPath.of("/Docs/report.pdf"))
    }

    @Test
    fun `the same install hashes the same after a restart`() {
        val dir = install("restart")
        LogPath.use(dir)
        val before = LogPath.of("/Docs/report.pdf")
        LogPath.reset()
        LogPath.use(dir)
        assertEquals(before, LogPath.of("/Docs/report.pdf"))
    }

    @Test
    fun `a stored key is the key that hashes, before and after a restart`() {
        val dir = install("seeded")
        val key = ByteArray(32) { (it * 7 + 1).toByte() }
        Files.write(dir.resolve(LogPath.KEY_FILE), key)
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        val expected = mac.doFinal("/Docs/report.pdf".toByteArray()).joinToString("") { "%02x".format(it) }.take(12)

        LogPath.use(dir)
        assertEquals(expected, LogPath.of("/Docs/report.pdf"))
        LogPath.reset()
        LogPath.use(dir)
        assertEquals(expected, LogPath.of("/Docs/report.pdf"))
    }

    @Test
    fun `a key file wider than owner only is tightened when it is read`() {
        val dir = install("wide")
        val keyFile = dir.resolve(LogPath.KEY_FILE)
        val key = ByteArray(32) { (it * 3 + 5).toByte() }
        Files.write(keyFile, key)
        assumeTrue("owner-only is a POSIX property", Files.getFileStore(keyFile).supportsFileAttributeView("posix"))
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-r--r--"))

        LogPath.use(dir)

        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(keyFile))
        assertEquals(expectedUnder(key, "/Docs/report.pdf"), LogPath.of("/Docs/report.pdf"))
    }

    @Test
    fun `a path never appears in its hashed form`() {
        LogPath.use(install("clear"))
        val hashed = LogPath.of("/Private/taxes-2025.pdf")
        assertFalse(hashed.contains("taxes"))
        assertFalse(hashed.contains("Private"))
    }

    @Test
    fun `the key file is made once, owner-only, and reused`() {
        val dir = install("key")
        LogPath.use(dir)
        val keyFile = dir.resolve(LogPath.KEY_FILE)
        if (Files.getFileStore(keyFile).supportsFileAttributeView("posix")) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(keyFile))
        }
        val bytes = Files.readAllBytes(keyFile)
        LogPath.use(dir)
        assertContentEquals(bytes, Files.readAllBytes(keyFile))
        assertEquals(listOf(LogPath.KEY_FILE), Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `an unusable key never stops logging and never yields the clear path`() {
        LogPath.use(scratch.resolve("no-such-folder"))
        assertTrue(twelveHex.matches(LogPath.of("/Docs/report.pdf")))

        val folderInPlace = install("folder")
        Files.createDirectories(folderInPlace.resolve(LogPath.KEY_FILE))
        LogPath.use(folderInPlace)
        assertTrue(twelveHex.matches(LogPath.of("/Docs/report.pdf")))
    }

    @Test
    fun `an empty key file is replaced with a working key after a start`() {
        val dir = install("empty")
        val keyFile = dir.resolve(LogPath.KEY_FILE)
        Files.write(keyFile, ByteArray(0))

        LogPath.use(dir)

        assertTrue(Files.size(keyFile) == expectedKeySize.toLong(), "a start must leave a key, not an empty file")
        assertEquals(expectedUnder(Files.readAllBytes(keyFile), "/Docs/report.pdf"), LogPath.of("/Docs/report.pdf"))
    }

    @Test
    fun `a short key file is replaced with a working key after a start`() {
        val dir = install("short")
        val keyFile = dir.resolve(LogPath.KEY_FILE)
        Files.write(keyFile, byteArrayOf(1, 2, 3))

        LogPath.use(dir)

        assertTrue(Files.size(keyFile) == expectedKeySize.toLong(), "a start must leave a key, not a 3-byte file")
        assertEquals(expectedUnder(Files.readAllBytes(keyFile), "/Docs/report.pdf"), LogPath.of("/Docs/report.pdf"))
    }

    @Test
    fun `the hash is stable across two starts after a repair`() {
        val dir = install("repair")
        Files.write(dir.resolve(LogPath.KEY_FILE), ByteArray(0))
        val keyFile = dir.resolve(LogPath.KEY_FILE)
        LogPath.use(dir)
        assertTrue(Files.size(keyFile) == expectedKeySize.toLong(), "the repair must leave a key on disk")
        val afterRepair = LogPath.of("/Docs/report.pdf")
        assertEquals(expectedUnder(Files.readAllBytes(keyFile), "/Docs/report.pdf"), afterRepair)

        LogPath.reset()
        LogPath.use(dir)
        assertEquals(afterRepair, LogPath.of("/Docs/report.pdf"))
    }

    @Test
    fun `two starts racing over one corrupt key return the same bytes`() {
        val dir = install("race")
        val keyFile = dir.resolve(LogPath.KEY_FILE)
        val attempts = 40
        var fired = 0
        var mismatches = 0
        repeat(attempts) {
            LogPath.reset()
            Files.write(keyFile, ByteArray(0))
            var otherStart: String? = null
            // The hook plays the other start's real steps — a full LogPath.use of the same install, whose repair
            // replaces the corrupt file with its own key — inside this start's repair window.
            LogPath.onRepairPhase = { phase ->
                if (phase == LogPath.RepairPhase.TEMP_WRITTEN) {
                    LogPath.onRepairPhase = null
                    fired++
                    LogPath.reset()
                    LogPath.use(dir)
                    otherStart = LogPath.of("/Docs/report.pdf")
                }
            }
            LogPath.use(dir)
            LogPath.onRepairPhase = null
            val disk = Files.readAllBytes(keyFile)
            val thisStart = LogPath.of("/Docs/report.pdf")
            if (otherStart == null || otherStart != thisStart || thisStart != expectedUnder(disk, "/Docs/report.pdf")) mismatches++
        }
        assertEquals(attempts, fired, "the hook must fire at every attempt's repair temp")
        assertEquals(0, mismatches, "starts that raced over one corrupt key returned different bytes")
    }

    @Test
    fun `a start whose key is replaced again before it reads adopts the file's bytes`() {
        val dir = install("adopt")
        val keyFile = dir.resolve(LogPath.KEY_FILE)
        Files.write(keyFile, ByteArray(0))
        var otherKey: ByteArray? = null
        // Another start's move lands between this start's move and its adopt: the other start probed the corrupt
        // file earlier and publishes its key only now, over this start's.
        LogPath.onRepairPhase = { phase ->
            if (phase == LogPath.RepairPhase.MOVED) {
                LogPath.onRepairPhase = null
                otherKey = publishOtherKey(keyFile, "adopt")
            }
        }
        LogPath.use(dir)
        LogPath.onRepairPhase = null

        assertTrue(otherKey != null, "the MOVED phase must fire for the interleave to be played")
        val disk = Files.readAllBytes(keyFile)
        assertContentEquals(otherKey, disk)
        assertEquals(expectedUnder(disk, "/Docs/report.pdf"), LogPath.of("/Docs/report.pdf"))
    }

    @Test
    fun `a failed replace leaves the file that was there`() {
        val dir = install("failed-replace")
        val keyFile = dir.resolve(LogPath.KEY_FILE)
        Files.write(keyFile, ByteArray(0))
        var otherKey: ByteArray? = null
        // After this start has verified the corrupt file, another start publishes its valid key, and this start's
        // own replace then fails: its repair temp is gone, so the move throws and nothing of theirs is touched.
        LogPath.onRepairPhase = { phase ->
            if (phase == LogPath.RepairPhase.VERIFIED) {
                LogPath.onRepairPhase = null
                otherKey = publishOtherKey(keyFile, "failed")
                removeRepairTemps(keyFile)
            }
        }
        LogPath.use(dir)
        LogPath.onRepairPhase = null

        assertTrue(otherKey != null, "the VERIFIED phase must fire for the interleave to be played")
        assertTrue(Files.exists(keyFile), "the failed replace must leave the key that was there")
        val disk = Files.readAllBytes(keyFile)
        assertContentEquals(otherKey, disk)
        assertEquals(listOf(LogPath.KEY_FILE), Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() })
        assertTrue(twelveHex.matches(LogPath.of("/Docs/report.pdf")))
        assertTrue(LogPath.of("/Docs/report.pdf") != expectedUnder(disk, "/Docs/report.pdf"), "the failed replace falls back, as before")
    }

    /** Another start's move, played by a hook: its own owner-only temp, moved over the key file atomically. */
    private fun publishOtherKey(
        keyFile: Path,
        tag: String,
    ): ByteArray {
        val key = ByteArray(expectedKeySize) { (it * 17 + 5).toByte() }
        val temp = keyFile.resolveSibling("$tag-move-${System.nanoTime()}.tmp")
        Files.write(temp, key)
        Files.move(temp, keyFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        Files.deleteIfExists(temp)
        return key
    }

    /** Removes every repair temp in the key's folder, so this start's own replace fails on a missing source. */
    private fun removeRepairTemps(keyFile: Path) {
        Files.list(keyFile.parent).use { entries ->
            entries.filter { it.fileName.toString().startsWith(LogPath.KEY_FILE) && it.fileName.toString().endsWith(".tmp") }
                .forEach { Files.deleteIfExists(it) }
        }
    }

    @AfterTest
    fun clearHook() {
        LogPath.onRepairPhase = null
    }

    @Test
    fun `a path passed on its own is hashed in full`() {
        val root = scratch.resolve("Sync Root")
        LogPath.use(install("whole"), listOf(root))
        val clear = "$root/Docs/O'Brien report [draft], 2: the sequel.txt"
        val message = LogPath.message(clear)
        assertEquals(LogPath.of(clear), message)
        assertFalse(message.orEmpty().contains("Brien"))
        assertFalse(message.orEmpty().contains("draft"))
    }

    @Test
    fun `a free-form line that cannot be split yields null`() {
        val root = scratch.resolve("Sync Root")
        LogPath.use(install("split"), listOf(root))
        val clear = "$root/Docs/report.pdf"
        assertNull(LogPath.message("Could not read $clear: denied"))
        assertNull(LogPath.message("Could not read $clear, retrying"))
        assertNull(LogPath.message("Could not read $clear"))
        assertNull(LogPath.message("moved $clear to $clear"))
    }

    @Test
    fun `a path that repeats the root uses of rather than message`() {
        val root = Path.of("/sync")
        val clear = root.resolve("archive").resolve("sync").resolve("item").toString()
        LogPath.use(install("repeated"), listOf(root))

        assertNull(LogPath.message(clear))
        assertTrue(twelveHex.matches(LogPath.of(clear)))
        assertNotEquals(LogPath.of("$root/archive"), LogPath.of(clear))
    }

    @Test
    fun `a filesystem root is ambiguous in a message with nested separators`() {
        val root = Path.of("/")
        val clear = root.resolve("archive").resolve("item").toString()
        LogPath.use(install("filesystem-root"), listOf(root))

        assertNull(LogPath.message(clear))
        assertTrue(twelveHex.matches(LogPath.of(clear)))
    }

    @Test
    fun `the root matches without regard to case on windows and exact case elsewhere`() {
        val dir = install("case")
        val root = Path.of("C:\\Users\\me\\Sync Root")
        val lower = "c:\\users\\me\\sync root\\Docs\\report.pdf"
        val upper = root.toString() + "\\Docs\\report.pdf"

        val windows = System.setProperty("os.name", "Windows 10")
        try {
            LogPath.use(dir, listOf(root))
            assertEquals(LogPath.of(lower), LogPath.message(lower))
            assertEquals(LogPath.of(upper), LogPath.message(upper))
        } finally {
            System.setProperty("os.name", windows)
        }

        val posix = System.setProperty("os.name", "Linux")
        try {
            LogPath.use(dir, listOf(root))
            assertEquals(lower, LogPath.message(lower))
            assertEquals(LogPath.of(upper), LogPath.message(upper))
        } finally {
            System.setProperty("os.name", posix)
        }
    }

    @Test
    fun `a message without a known root only redacts urls`() {
        LogPath.use(install("plain"))
        assertEquals("plain words", LogPath.message("plain words"))
        assertEquals("GET https://h.example/p?<redacted> failed", LogPath.message("GET https://h.example/p?tempauth=zz failed"))
    }
}
