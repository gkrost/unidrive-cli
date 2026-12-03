package org.krost.unidrive.xtra

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.UploadSource
import org.krost.unidrive.UploadSourceChangedException
import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.testing.TestScratch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// GHSA-2gr6 item 2: the AES-GCM upload derives its ciphertext on every read instead of staging it in the shared temp folder.
class XtraCiphertextSourceTest {
    private val dir = TestScratch.directory("xtra-ciphertext-source")
    private val strategy = AesGcmStrategy.symmetric(lazy { XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).also { it.generate("testpass1234".toCharArray()) } })

    // A plaintext in memory whose bytes a test can change behind the source's back (size and mtime stay).
    private class MemorySource(
        var bytes: ByteArray,
    ) : UploadSource {
        val opens = mutableListOf<Long>()
        override val length: Long = bytes.size.toLong()
        override val modifiedMillis: Long = 1_700_000_000_000
        override val createdMillis: Long? = 1_600_000_000_000
        override val resumeKey: String? = null
        override val localPath: Path? = null

        override fun open(offset: Long): InputStream {
            opens += offset
            return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
        }

        override fun ensureUnchanged() {
            if (bytes.size.toLong() != length) throw UploadSourceChangedException("size changed")
        }
    }

    private fun sealed(plain: UploadSource): Pair<XtraCiphertextSource, ByteArray> {
        val fileKey = Random.nextBytes(32)
        val iv = Random.nextBytes(strategy.ivLength)
        val header = XtraHeader.serialize(strategy.algorithmId, strategy.wrapFileKey(fileKey), iv)
        val source = XtraCiphertextSource(plain, header, strategy.segmentSealer(fileKey, iv, header))
        // What the strategy's own whole-stream encrypt writes for the same key, IV and header.
        val reference = ByteArrayOutputStream().also { out ->
            out.write(header)
            plain.open(0).use { strategy.encrypt(it, out, fileKey, iv, header) }
        }.toByteArray()
        return source to reference
    }

    @Test
    fun `the derived ciphertext is the strategy's own, and every offset reads its tail`() {
        for (size in listOf(0, 1, 65_535, 65_536, 65_537, 3 * 65_536 + 17)) {
            val (source, reference) = sealed(MemorySource(Random.nextBytes(size)))
            assertEquals(reference.size.toLong(), source.length, "length of $size bytes")
            assertContentEquals(reference, source.open(0).use { it.readAllBytes() }, "full read of $size bytes")
            val headerSize = reference.size - (size + 16 * maxOf(1, (size + 65_535) / 65_536))
            val offsets = listOf(1, headerSize - 1, headerSize, headerSize + 1, headerSize + 65_552, headerSize + 65_553, reference.size - 1, reference.size)
            for (offset in offsets.filter { it in 0..reference.size }.distinct()) {
                val tail = source.open(offset.toLong()).use { it.readAllBytes() }
                assertContentEquals(reference.copyOfRange(offset, reference.size), tail, "offset $offset of $size bytes")
            }
        }
    }

    @Test
    fun `a plaintext changed after the first pass is refused before its segment is sealed`() {
        val plain = MemorySource(Random.nextBytes(3 * 65_536))
        val (source, _) = sealed(plain)
        plain.bytes = plain.bytes.copyOf().also { it[65_536 + 5] = (it[65_536 + 5] + 1).toByte() }
        source.open(0).use { input ->
            // The first segment is unchanged and seals; the second one is refused.
            input.readNBytes(100)
            assertFailsWith<UploadSourceChangedException> { input.readAllBytes() }
        }
    }

    @Test
    fun `the source answers the plaintext's times and digest and neither a resume key nor a path`() {
        val bytes = Random.nextBytes(70_000)
        val (source, _) = sealed(MemorySource(bytes))
        assertEquals(1_700_000_000_000, source.modifiedMillis)
        assertEquals(1_600_000_000_000, source.createdMillis)
        assertNull(source.resumeKey)
        assertNull(source.localPath)
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), source.plaintextSha256)
    }

    @Test
    fun `an upload whose plaintext changes mid-read starts over under a new key and IV and stages nothing in the temp root`() {
        val file = dir.resolve("changing.bin").also { Files.write(it, Random.nextBytes(200_000)) }
        val headers = mutableListOf<ByteArray>()
        val stored = mutableMapOf<String, ByteArray>()
        val inner = object : CloudProvider by FakeCloudProvider() {
            override suspend fun upload(
                source: UploadSource,
                remotePath: String,
                existingRemoteId: String?,
                ifMatchETag: String?,
                onProgress: ((Long, Long) -> Unit)?,
            ): CloudItem {
                assertNull(source.localPath, "the inner provider must not get a path to read")
                source.open(0).use { input ->
                    headers += input.readNBytes(64)
                    if (headers.size == 1) {
                        // An edit that keeps the size and the mtime: only the segment digests can tell.
                        val mtime = Files.getLastModifiedTime(file)
                        Files.write(file, Random.nextBytes(200_000))
                        Files.setLastModifiedTime(file, mtime)
                    }
                    stored[remotePath] = headers.last() + input.readAllBytes()
                }
                return CloudItem("id", "changing.bin", remotePath, source.length, false, null, null, null, null)
            }
        }
        val before = tempRootXtraFiles()
        val answer = runBlocking { XtraEncryptedProvider(inner, strategy).upload(file, "/changing.bin", null, null, null) }
        assertEquals(2, headers.size, "the changed plaintext restarts the upload once")
        assertFalse(headers[0].contentEquals(headers[1]), "the second attempt seals under a new key and IV")
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))), answer.sentSha256)
        assertEquals(before, tempRootXtraFiles(), "an AES-GCM upload stages no xtra-*.tmp in the temp root")
        // The stored ciphertext decrypts to the file as it is now.
        val out = dir.resolve("roundtrip.bin")
        val reader = object : CloudProvider by FakeCloudProvider() {
            override suspend fun download(remotePath: String, destination: Path): Long {
                Files.write(destination, stored.getValue(remotePath))
                return Files.size(destination)
            }
        }
        runBlocking { XtraEncryptedProvider(reader, strategy).download("/changing.bin", out) }
        assertContentEquals(Files.readAllBytes(file), Files.readAllBytes(out))
    }

    @Test
    fun `a plaintext that keeps changing gives up after three attempts`() {
        val file = dir.resolve("always-changing.bin").also { Files.write(it, Random.nextBytes(100_000)) }
        var attempts = 0
        val inner = object : CloudProvider by FakeCloudProvider() {
            override suspend fun upload(
                source: UploadSource,
                remotePath: String,
                existingRemoteId: String?,
                ifMatchETag: String?,
                onProgress: ((Long, Long) -> Unit)?,
            ): CloudItem {
                attempts++
                Files.write(file, Random.nextBytes(100_000 + attempts))
                source.open(0).use { it.readAllBytes() }
                error("unreachable: the open must refuse")
            }
        }
        assertFailsWith<UploadSourceChangedException> {
            runBlocking { XtraEncryptedProvider(inner, strategy).upload(file, "/always.bin", null, null, null) }
        }
        assertEquals(3, attempts)
    }

    @Test
    fun `the staging folder is this process's own, not the temp root, and owner-only on POSIX`() {
        val staged = XtraStaging.newFile()
        try {
            val folder = staged.parent
            assertNotEquals(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath(), folder.toAbsolutePath())
            assertTrue(folder.fileName.toString().startsWith("unidrive-xtra-"))
            assumeTrue("needs a POSIX file system", Files.getFileStore(folder).supportsFileAttributeView("posix"))
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(folder))
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    @Test
    fun `the sweep removes staging a day old and keeps what is younger`() {
        val root = TestScratch.directory("xtra-staging-sweep")
        val now = System.currentTimeMillis()
        val old = FileTime.fromMillis(now - TimeUnit.HOURS.toMillis(25))
        val oldDir = Files.createDirectory(root.resolve("unidrive-xtra-old")).also { Files.write(it.resolve("xtra-1.tmp"), byteArrayOf(1)) }
        Files.setLastModifiedTime(oldDir, old)
        val oldFile = Files.write(root.resolve("xtra-legacy.tmp"), byteArrayOf(1)).also { Files.setLastModifiedTime(it, old) }
        val youngDir = Files.createDirectory(root.resolve("unidrive-xtra-young"))
        val foreign = Files.write(root.resolve("other.tmp"), byteArrayOf(1)).also { Files.setLastModifiedTime(it, old) }
        XtraStaging.sweep(root, now)
        assertFalse(Files.exists(oldDir))
        assertFalse(Files.exists(oldFile))
        assertTrue(Files.exists(youngDir))
        assertTrue(Files.exists(foreign))
    }

    @Test
    fun `the sweep does not follow a symlink or junction into another directory`() {
        val root = TestScratch.directory("xtra-staging-sweep-link")
        val target = TestScratch.directory("xtra-staging-sweep-target")
        val victim = Files.write(target.resolve("keep.txt"), byteArrayOf(42))
        val now = System.currentTimeMillis()
        val old = FileTime.fromMillis(now - TimeUnit.HOURS.toMillis(25))
        Files.setLastModifiedTime(target, old)
        val link = root.resolve("unidrive-xtra-link")
        val created =
            runCatching { Files.createSymbolicLink(link, target); true }.getOrElse {
                // On Windows without Developer Mode, NTFS directory junctions still work unprivileged.
                val proc = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).start()
                proc.waitFor() == 0 && Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            }
        assumeTrue("could not create symlink or junction", created)
        XtraStaging.sweep(root, now)
        assertTrue(Files.exists(victim), "sweep must never delete through a symlink or junction")
    }

    @Test
    fun `open closes the plaintext stream if the initial segment fails verification`() {
        val bytes = Random.nextBytes(65_536)
        var openCount = 0
        var closeCount = 0
        val plain =
            object : UploadSource {
                var current = bytes.copyOf()
                override val length: Long = bytes.size.toLong()
                override val modifiedMillis: Long = 1_700_000_000_000
                override val createdMillis: Long? = null
                override val resumeKey: String? = null
                override val localPath: Path? = null

                override fun open(offset: Long): InputStream {
                    openCount++
                    val delegate = ByteArrayInputStream(current, offset.toInt(), current.size - offset.toInt())
                    return object : InputStream() {
                        override fun read(): Int = delegate.read()

                        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)

                        override fun close() {
                            closeCount++
                            delegate.close()
                        }
                    }
                }

                override fun ensureUnchanged() = Unit
            }
        val (source, reference) = sealed(plain)
        val headerSize = reference.size - (bytes.size + 16)
        plain.current[0] = (plain.current[0].toInt() xor 0xFF).toByte()
        assertFailsWith<UploadSourceChangedException> { source.open(headerSize.toLong()) }
        assertEquals(openCount, closeCount, "plaintext stream opened in CiphertextStream.init must be closed on failure")
    }

    private fun tempRootXtraFiles(): Set<String> =
        Files.list(Path.of(System.getProperty("java.io.tmpdir"))).use { entries ->
            entries.map { it.fileName.toString() }.filter { it.startsWith("xtra-") && it.endsWith(".tmp") }.toList().toSet()
        }
}
