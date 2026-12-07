package org.krost.unidrive.internxt

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.PathUploadSource
import org.krost.unidrive.ProviderException
import org.krost.unidrive.UploadSource
import org.krost.unidrive.testing.TestScratch
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The small-file upload path (InternxtSmallUpload.kt): one streamed encrypt pass into the PUT, no `.enc`, one sidecar
 * (FINISH_DONE) per file. Its crash and retry rules: a failed PUT re-encrypts under fresh index bytes, a failed finish
 * does not re-PUT, a failed create resumes from the record without a second PUT or a second visible file.
 */
class InternxtSmallUploadTest {
    private val tmp: Path = TestScratch.directory("ud-small-upload-")
    private val bucket = "6928426c1a2316b856c9ab81"
    private val mnemonic = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val crypto = InternxtCrypto()
    private val content = ByteArray(300_001) { ((it * 31 + it / 7) % 251).toByte() }

    @AfterTest
    fun cleanUp() {
        tmp.toFile().deleteRecursively()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    // The plaintext of [ciphertext] under the index the finish named: AES-CTR decrypts with the encrypting cipher.
    private fun decrypt(
        ciphertext: ByteArray,
        indexHex: String,
    ): ByteArray {
        val index = InternxtCrypto.hexToBytes(indexHex)
        val fileKey = crypto.deriveFileKey(crypto.deriveBucketKey(crypto.mnemonicToSeed(mnemonic), bucket), index)
        return crypto.createContentEncryptCipher(fileKey, index.copyOfRange(0, 16)).doFinal(ciphertext)
    }

    private fun finishIndex(drive: UploadDrive, n: Int) = drive.finishBodies[n]["index"]!!.jsonPrimitive.content

    private fun finishHash(drive: UploadDrive, n: Int) =
        drive.finishBodies[n]["shards"]!!.jsonArray.single().jsonObject["hash"]!!.jsonPrimitive.content

    private fun finishShardUuid(drive: UploadDrive, n: Int) =
        drive.finishBodies[n]["shards"]!!.jsonArray.single().jsonObject["uuid"]!!.jsonPrimitive.content

    private fun tombstoneDir() = tmp.resolve("upload-tombstones")

    private fun stagedFiles(): List<String> =
        if (Files.isDirectory(tombstoneDir())) tombstoneDir().listDirectoryEntries().map { it.name }.filter { it.endsWith(".enc") } else emptyList()

    private fun local(name: String = "doc.bin"): Path = tmp.resolve("src").also { Files.createDirectories(it) }.resolve(name).also { Files.write(it, content) }

    // The stages of every sidecar write, through the store's write seam (each write is one forced, owner-only replace).
    private fun countWrites(
        provider: InternxtProvider,
        stages: CopyOnWriteArrayList<UploadTombstone.Stage>,
    ) {
        provider.tombstoneStore.writeFailure = { stages += it.stage; null }
    }

    private class CountingSource(
        private val inner: UploadSource,
    ) : UploadSource by inner {
        val opens = AtomicInteger()

        override fun open(offset: Long): InputStream {
            opens.incrementAndGet()
            return inner.open(offset)
        }
    }

    @Test
    fun `a small file goes up in one pass with no staged ciphertext, and the PUT body is its ciphertext`() =
        runTest {
            val drive = UploadDrive()
            val provider = rootedInternxtProvider(tmp, drive.engine)
            val file = local()
            drive.onShardPut = { assertEquals(emptyList(), stagedFiles(), "nothing is staged while the PUT runs") }
            val source = CountingSource(PathUploadSource(file))
            try {
                val item = provider.upload(source, "/doc.bin", existingRemoteId = null, ifMatchETag = null, onProgress = null)

                assertEquals(1, source.opens.get(), "the source is read once: no fingerprint pass, no staging pass")
                val body = drive.shardPutBodies.single()
                assertEquals(content.size, body.size, "AES-CTR: the ciphertext is as long as the plaintext")
                assertContentEquals(content, decrypt(body, finishIndex(drive, 0)), "the body decrypts to the source under the finished index")
                assertEquals(hex(Ripemd160.digest(sha256(body))), finishHash(drive, 0), "the finish names the hash of the bytes sent")
                assertEquals(hex(sha256(content)), item.sentSha256)
                assertEquals(listOf(content.size.toLong()), drive.createSizes)
                assertEquals(emptyList(), stagedFiles())
                assertNull(provider.tombstoneStore.read(UploadTombstoneStore.pathHash(file.toAbsolutePath().toString())), "the record goes once the file is created")
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a small file writes one durable sidecar, a staged one still writes all five`() =
        runTest {
            val drive = UploadDrive()
            val stages = CopyOnWriteArrayList<UploadTombstone.Stage>()
            val small = rootedInternxtProvider(tmp, drive.engine)
            countWrites(small, stages)
            try {
                small.upload(local("small.bin"), "/small.bin", existingRemoteId = null, onProgress = null)
                assertEquals(listOf(UploadTombstone.Stage.FINISH_DONE), stages.toList(), "one record, after the finish")
            } finally {
                small.close()
            }

            stages.clear()
            val staged =
                rootedInternxtProvider(tmp, drive.engine, smallUploadMaxBytes = content.size - 1L)
            countWrites(staged, stages)
            try {
                staged.upload(local("staged.bin"), "/staged.bin", existingRemoteId = null, onProgress = null)
                assertEquals(
                    listOf(
                        UploadTombstone.Stage.ENCRYPTING,
                        UploadTombstone.Stage.PUT_PENDING,
                        UploadTombstone.Stage.PUT_PENDING,
                        UploadTombstone.Stage.PUT_DONE,
                        UploadTombstone.Stage.FINISH_DONE,
                    ),
                    stages.toList(),
                    "above the threshold the staged path is unchanged",
                )
            } finally {
                staged.close()
            }
        }

    @Test
    fun `a file above the threshold is staged to an enc file as before`() =
        runTest {
            val drive = UploadDrive()
            val provider = rootedInternxtProvider(tmp, drive.engine, smallUploadMaxBytes = content.size - 1L)
            val staged = CopyOnWriteArrayList<List<String>>()
            drive.onShardPut = { staged += stagedFiles() }
            try {
                provider.upload(local(), "/doc.bin", existingRemoteId = null, onProgress = null)

                assertEquals(1, staged.single().size, "the staged path PUTs from its .enc")
                assertContentEquals(content, decrypt(drive.shardPutBodies.single(), finishIndex(drive, 0)))
                assertEquals(emptyList(), stagedFiles(), "and removes it on success")
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a failed PUT is retried with a fresh key, and only the PUT that landed is finished`() =
        runTest {
            val drive = UploadDrive().apply { shardPutFault = { call -> if (call == 1) HttpStatusCode.ServiceUnavailable else null } }
            val provider = rootedInternxtProvider(tmp, drive.engine)
            try {
                provider.upload(local(), "/doc.bin", existingRemoteId = null, onProgress = null)

                assertEquals(2, drive.shardPutBodies.size)
                val (first, second) = drive.shardPutBodies
                assertFalse(first.contentEquals(second), "the second PUT is not the first keystream again")
                assertEquals(1, drive.finishBodies.size, "only one finish")
                assertContentEquals(content, decrypt(second, finishIndex(drive, 0)), "the finish names the index of the PUT that landed")
                assertEquals(hex(Ripemd160.digest(sha256(second))), finishHash(drive, 0))
                assertEquals(1, drive.files.size)
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a retried PUT starts a session of its own, not the first attempt's presigned URL`() =
        runTest {
            val drive = UploadDrive().apply { shardPutFault = { call -> if (call == 1) HttpStatusCode.ServiceUnavailable else null } }
            val provider = rootedInternxtProvider(tmp, drive.engine)
            try {
                provider.upload(local(), "/doc.bin", existingRemoteId = null, onProgress = null)

                assertEquals(2, drive.shardPutUrls.size)
                assertNotEquals(drive.shardPutUrls[0], drive.shardPutUrls[1], "every PUT attempt drives its own session")
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a cut first PUT that lands after the retried one leaves the finished shard decrypting under the finished index`() =
        runTest {
            val drive = UploadDrive().apply { shardPutCut = { call -> call == 1 } }
            val provider = rootedInternxtProvider(tmp, drive.engine)
            try {
                provider.upload(local(), "/doc.bin", existingRemoteId = null, onProgress = null)

                assertEquals(2, drive.shardPutBodies.size, "the cut PUT was retried")
                assertEquals(1, drive.finishBodies.size)
                val finished = checkNotNull(drive.shardContents[finishShardUuid(drive, 0)]) { "the shard the finish names holds bytes" }
                assertContentEquals(
                    content,
                    decrypt(finished, finishIndex(drive, 0)),
                    "the finished shard decrypts under the finished index, though the cut PUT's bytes landed after the retry's",
                )
                assertEquals(1, drive.files.size)
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a failed finish is retried without a second PUT`() =
        runTest {
            val drive = UploadDrive().apply { finishFault = { call -> if (call == 1) HttpStatusCode.BadGateway else null } }
            val provider = rootedInternxtProvider(tmp, drive.engine)
            try {
                provider.upload(local(), "/doc.bin", existingRemoteId = null, onProgress = null)

                assertEquals(1, drive.shardPutBodies.size, "the landed PUT is held in memory across the ladder")
                assertEquals(2, drive.finishBodies.size)
                assertEquals(finishIndex(drive, 0), finishIndex(drive, 1), "the same index is finished again")
                assertEquals(1, drive.files.size)
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a create that failed after the finish resumes from the record, with no second PUT and no second file`() =
        runTest {
            val drive = UploadDrive().apply { entryPerFinish = true }
            drive.createFault = { call, _ -> if (call == 1) HttpStatusCode.Forbidden else null } // not repeated by the write ladder
            val provider = rootedInternxtProvider(tmp, drive.engine)
            val file = local()
            val pathHash = UploadTombstoneStore.pathHash(file.toAbsolutePath().toString())
            try {
                assertFailsWith<InternxtApiException> { provider.upload(file, "/doc.bin", existingRemoteId = null, onProgress = null) }
                val record = assertNotNull(provider.tombstoneStore.read(pathHash), "the finished commit is recorded")
                assertEquals(UploadTombstone.Stage.FINISH_DONE, record.stage)
                assertEquals("bucket-entry-1-1", record.bridgeFileId)
                assertEquals(emptyList(), stagedFiles(), "and nothing is staged for it")

                val item = provider.upload(file, "/doc.bin", existingRemoteId = null, onProgress = null)

                assertEquals(1, drive.shardPutBodies.size, "the resume sends nothing again")
                assertEquals(1, drive.finishBodies.size, "nor finishes a second bucket entry")
                assertEquals(listOf("bucket-entry-1-1"), drive.files.map { it.fileId })
                assertEquals("file-1", item.id)
                assertNull(provider.tombstoneStore.read(pathHash))
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a create that committed but lost its answer is adopted by the next attempt, not created twice`() =
        runTest {
            val drive = UploadDrive().apply { entryPerFinish = true }
            drive.createFault = { call, _ -> if (call == 1) HttpStatusCode.Forbidden else null } // not repeated by the write ladder
            drive.storeBeforeFault = true
            val provider = rootedInternxtProvider(tmp, drive.engine)
            val file = local()
            try {
                assertFailsWith<InternxtApiException> { provider.upload(file, "/doc.bin", existingRemoteId = null, onProgress = null) }
                assertEquals(1, drive.files.size, "the create had landed")

                val item = provider.upload(file, "/doc.bin", existingRemoteId = null, onProgress = null)

                assertEquals(1, drive.files.size, "no second visible file")
                assertEquals(drive.files.single().uuid, item.id, "the landed file is adopted by its bucket entry")
                assertEquals(1, drive.shardPutBodies.size)
                assertEquals(1, drive.finishBodies.size)
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a record of a changed file is not resumed, the new content goes up afresh`() =
        runTest {
            val drive = UploadDrive().apply { entryPerFinish = true }
            drive.createFault = { call, _ -> if (call == 1) HttpStatusCode.Forbidden else null } // not repeated by the write ladder
            val provider = rootedInternxtProvider(tmp, drive.engine)
            val file = local()
            try {
                assertFailsWith<InternxtApiException> { provider.upload(file, "/doc.bin", existingRemoteId = null, onProgress = null) }
                val edited = content.copyOf().also { it[1234] = (it[1234] + 1).toByte() }
                val mtime = Files.getLastModifiedTime(file)
                Files.write(file, edited)
                Files.setLastModifiedTime(file, mtime) // same size, same mtime: only the fingerprint tells

                provider.upload(file, "/doc.bin", existingRemoteId = null, onProgress = null)

                assertEquals(2, drive.shardPutBodies.size, "the edit is uploaded")
                assertContentEquals(edited, decrypt(drive.shardPutBodies[1], finishIndex(drive, 1)))
                assertEquals(listOf("bucket-entry-1-2"), drive.files.map { it.fileId })
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a source that grows during the pass is refused before its body is complete, and nothing is finished`() =
        runTest {
            val drive = UploadDrive()
            val provider = rootedInternxtProvider(tmp, drive.engine)
            val file = local()
            val growing =
                object : UploadSource by PathUploadSource(file) {
                    override fun open(offset: Long): InputStream = ByteArrayInputStream(content + ByteArray(10))
                }
            try {
                val e = assertFailsWith<ProviderException> { provider.upload(growing, "/doc.bin", existingRemoteId = null, ifMatchETag = null, onProgress = null) }

                assertTrue(e.message!!.contains("changed while it was being read"), e.message)
                assertEquals(emptyList(), drive.finishBodies)
                assertEquals(emptyList(), drive.createSizes)
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a file that vanished before its pass fails at once with its own type, and no session is started`() =
        runTest {
            val drive = UploadDrive()
            val provider = rootedInternxtProvider(tmp, drive.engine)
            val file = local()
            val source = PathUploadSource(file)
            Files.delete(file)
            try {
                assertFailsWith<java.nio.file.NoSuchFileException> { provider.upload(source, "/doc.bin", existingRemoteId = null, ifMatchETag = null, onProgress = null) }

                assertEquals(0, drive.startCalls.get(), "not retried like a broken connection")
                assertEquals(emptyList(), drive.shardPutBodies)
            } finally {
                provider.close()
            }
        }

    @Test
    fun `the encrypt pass gives one AES-CTR pass and the digests of both sides`() {
        val key = ByteArray(32) { it.toByte() }
        val iv = ByteArray(16) { (it * 3).toByte() }
        val plain = ByteArray(700_000 + 5) { (it % 251).toByte() }
        val pass = EncryptPassStream(plain.inputStream(), crypto.createContentEncryptCipher(key, iv), plain.size.toLong(), "/p")

        val out = pass.readAllBytes()

        val expected = crypto.createContentEncryptCipher(key, iv).doFinal(plain)
        assertContentEquals(expected, out)
        assertTrue(pass.complete)
        assertEquals(hex(sha256(expected)), pass.cipherSha256Hex())
        assertEquals(hex(sha256(plain)), pass.plainSha256Hex())
    }

    @Test
    fun `the encrypt pass hands out no last block of a source longer than declared, and fails on a shorter one`() {
        val key = ByteArray(32)
        val iv = ByteArray(16)
        val plain = ByteArray(600_000) { (it % 7).toByte() }

        val longer = EncryptPassStream((plain + byteArrayOf(1)).inputStream(), crypto.createContentEncryptCipher(key, iv), plain.size.toLong(), "/p")
        val handedOut = java.io.ByteArrayOutputStream()
        assertFailsWith<ProviderException> { longer.transferTo(handedOut) }
        assertTrue(handedOut.size() < plain.size, "${handedOut.size()} of ${plain.size} bytes handed out")
        assertFalse(longer.complete)
        assertNotNull(longer.failure)

        val shorter = EncryptPassStream(plain.copyOf(1000).inputStream(), crypto.createContentEncryptCipher(key, iv), plain.size.toLong(), "/p")
        assertFailsWith<ProviderException> { shorter.readAllBytes() }
        assertNotEquals(null, shorter.failure)
    }

    @Test
    fun `the encrypt pass is a body once, a replay under the same key is refused`() {
        val pass = EncryptPassStream(ByteArray(10).inputStream(), crypto.createContentEncryptCipher(ByteArray(32), ByteArray(16)), 10, "/p")

        pass.handOut()

        assertFailsWith<java.io.IOException> { pass.handOut() }
        assertFailsWith<java.io.IOException> { pass.requireSent() }
        pass.readAllBytes()
        pass.requireSent()
    }
}
