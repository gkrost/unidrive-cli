package org.krost.unidrive.internxt

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import org.krost.unidrive.testing.TestScratch

/**
 * #1440 item 1: no create path derives the file name's key any more. The PBKDF2-SHA512 derivation behind
 * encryptName (2,145 iterations per item, a fresh salt each time) was 12-29 % of the upload phase's Java
 * samples, for an encrypted `name` field the server does not need. A create sends the plain name; the
 * derivation remains only for the legacy listing fallback (decryptName), which no create runs.
 *
 * One test per create path, each counting encryptName calls on the provider's crypto:
 * the staged/small upload, the keep-both conflict copy, the empty file, the single folder,
 * and the bulk folder batch.
 */
class InternxtCreateNameDerivationTest {
    private val tmp: Path = TestScratch.directory("ud-name-derive-")

    private class CountingCrypto : InternxtCrypto() {
        val encryptNameCalls = AtomicInteger()

        override fun encryptName(
            plaintext: String,
            password: String,
            salt: ByteArray,
            iv: ByteArray,
        ): String {
            encryptNameCalls.incrementAndGet()
            return super.encryptName(plaintext, password, salt, iv)
        }
    }

    private fun withDrive(block: suspend (UploadDrive, InternxtProvider, CountingCrypto) -> Unit) =
        runTest {
            try {
                val crypto = CountingCrypto()
                val drive = UploadDrive()
                val provider =
                    rootedInternxtProvider(tmp, drive.engine, crypto = crypto).also { it.parentRelistDelayMs = 0 }
                try {
                    block(drive, provider, crypto)
                } finally {
                    provider.close()
                }
            } finally {
                tmp.toFile().deleteRecursively()
            }
        }

    @Test
    fun `uploading a new file derives no name key`() =
        withDrive { drive, provider, crypto ->
            val local = tmp.resolve("a.txt").also { Files.writeString(it, "hello") }

            val item = provider.upload(local, "/a.txt", existingRemoteId = null, onProgress = null)

            assertEquals("a", drive.files.single().plainName, "the upload landed")
            assertEquals(0, crypto.encryptNameCalls.get(), "the file create derives no name key")
        }

    @Test
    fun `a conflict copy derives no name key`() =
        withDrive { drive, provider, crypto ->
            // A remote a.txt of a different size and bucket entry: the first create is refused 409 and the
            // ladder keeps both, landing the local content under a conflict-suffixed name.
            drive.files += UploadDriveFile("file-existing", "a", "txt", 200L, "remote-bucket-entry", "root-folder-uuid")
            val local = tmp.resolve("a.txt").also { Files.writeString(it, "hello") }

            val item = provider.upload(local, "/a.txt", existingRemoteId = null, onProgress = null)

            assertEquals(2, drive.files.size, "the remote stays and the conflict copy lands beside it")
            assertEquals("file-existing", drive.files[0].uuid, "the remote is untouched")
            assertEquals("file-2", item.id, "the upload's item is the conflict copy")
            assertEquals(0, crypto.encryptNameCalls.get(), "the conflict copy derives no name key")
        }

    @Test
    fun `uploading an empty file derives no name key`() =
        withDrive { drive, provider, crypto ->
            val local = tmp.resolve("empty.txt").also { Files.write(it, ByteArray(0)) }

            val item = provider.upload(local, "/empty.txt", existingRemoteId = null, onProgress = null)

            assertEquals("empty", drive.files.single().plainName, "the empty file landed")
            assertEquals(0L, drive.files.single().size)
            assertEquals(0, crypto.encryptNameCalls.get(), "the empty-file create derives no name key")
        }

    @Test
    fun `creating a folder derives no name key`() =
        withDrive { drive, provider, crypto ->
            val folder = provider.createFolder("/t1")

            assertEquals("t1", drive.folders.single().plainName, "the folder landed")
            assertEquals("t1", folder.name)
            assertEquals(0, crypto.encryptNameCalls.get(), "the folder create derives no name key")
        }

    @Test
    fun `bulk-creating folders derives no name key`() =
        withDrive { drive, provider, crypto ->
            val folders = provider.createFolders(listOf("/alpha", "/beta"))

            assertEquals(listOf("alpha", "beta"), folders.map { it.name })
            assertEquals(listOf("alpha", "beta"), drive.folders.map { it.plainName }, "both folders landed")
            assertEquals(0, crypto.encryptNameCalls.get(), "the bulk folder create derives no name key")
        }
}
