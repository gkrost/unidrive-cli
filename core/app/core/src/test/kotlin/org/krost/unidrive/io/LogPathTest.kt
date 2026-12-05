package org.krost.unidrive.io

import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LogPathTest {
    private val scratch = TestScratch.directory("log-path")
    private val twelveHex = Regex("[0-9a-f]{12}")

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

        val truncated = install("truncated")
        Files.write(truncated.resolve(LogPath.KEY_FILE), byteArrayOf(1, 2, 3))
        LogPath.use(truncated)
        assertTrue(twelveHex.matches(LogPath.of("/Docs/report.pdf")))
        assertEquals(3L, Files.size(truncated.resolve(LogPath.KEY_FILE)))

        val folderInPlace = install("folder")
        Files.createDirectories(folderInPlace.resolve(LogPath.KEY_FILE))
        LogPath.use(folderInPlace)
        assertTrue(twelveHex.matches(LogPath.of("/Docs/report.pdf")))
    }

    @Test
    fun `a message loses its roots and keeps its words`() {
        val root = scratch.resolve("Sync Root")
        LogPath.use(install("message"), listOf(root))
        val clear = "$root/Docs/secret plan.txt"
        val message = LogPath.message("Could not read $clear: denied (https://host.example/a/b?sig=abc123&x=1)")
        assertEquals(
            "Could not read ${LogPath.of(clear)}: denied (https://host.example/a/b?<redacted>)",
            message,
        )
        assertFalse(message.contains("secret"))
    }

    @Test
    fun `a message without a known root only redacts urls`() {
        LogPath.use(install("plain"))
        assertEquals("plain words", LogPath.message("plain words"))
        assertEquals("GET https://h.example/p?<redacted> failed", LogPath.message("GET https://h.example/p?tempauth=zz failed"))
    }
}
