package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CloudItem
import org.krost.unidrive.InsecureShardUrlUploadException
import org.krost.unidrive.RemoteContentRefusedDownloadException
import org.krost.unidrive.sync.model.ConflictPolicy
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #1352, item 2 (recommendation Q6): a shard URL that is not https is the server's property, not the
 * bytes' — the refusal lifts without a change of the file or the object. An upload refusal is stamped
 * with its own token and a retry deadline, like a plan-limit refusal; a download refusal is retried on
 * the next pass instead of quarantining the row.
 */
class SchemeRefusalLiftTest {
    private lateinit var syncRoot: Path
    private lateinit var provider: FakeCloudProvider
    private lateinit var db: StateDatabase

    @BeforeTest
    fun setUp() {
        syncRoot = TestScratch.directory("unidrive-scheme-lift-test")
        provider = FakeCloudProvider()
        db = StateDatabase(TestScratch.directory("unidrive-scheme-lift-db").resolve("state.db"))
        db.initialize()
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    @Test
    fun `a scheme refusal of an upload lifts without a change of the file`() =
        runTest {
            provider.deltaItems = emptyList()
            Files.writeString(syncRoot.resolve("plain.txt"), "content")
            provider.uploadThrowByPath["/plain.txt"] =
                InsecureShardUrlUploadException("Internxt shard URL is not https; refusing to upload over an unprotected connection")
            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size)
            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size, "the unchanged file is not retried before its deadline")

            val parts = assertNotNull(db.uploadRefusal("/plain.txt")).split('|', limit = 4)
            assertEquals("insecure_shard_url", parts.last(), "the refusal is stamped with its own token behind the deadline")
            assertTrue(db.markUploadRefused("/plain.txt", "${parts[0]}|${parts[1]}|0|insecure_shard_url"))
            provider.uploadThrowByPath.remove("/plain.txt")
            engine().syncOnce()
            assertEquals(2, provider.uploadAttempts.size, "the refusal lifts at the deadline without a change of the file")
        }

    @Test
    fun `an unexpired scheme refusal of an upload still skips the unchanged file`() =
        runTest {
            provider.deltaItems = emptyList()
            Files.writeString(syncRoot.resolve("plain.txt"), "content")
            provider.uploadThrowByPath["/plain.txt"] =
                InsecureShardUrlUploadException("Internxt shard URL is not https; refusing to upload over an unprotected connection")
            engine().syncOnce()
            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size)

            val parts = assertNotNull(db.uploadRefusal("/plain.txt")).split('|', limit = 4)
            assertTrue(db.markUploadRefused("/plain.txt", "${parts[0]}|${parts[1]}|${System.currentTimeMillis() + 60_000}|insecure_shard_url"))
            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size, "the refusal holds until its deadline")
        }

    @Test
    fun `a scheme refusal of a download is retried on the next pass`() =
        runTest {
            provider.deltaItems = listOf(cloudItem("/plain.bin", size = 10))
            provider.files["/plain.bin"] = ByteArray(10)
            var downloadAttempts = 0
            provider.beforeDownload = {
                downloadAttempts++
                throw RemoteContentRefusedDownloadException(
                    "Internxt shard URL for plain.bin.mirror.unidrive-tmp is not https; refusing to download over an unprotected connection",
                    reason = "its shard is not served over https",
                )
            }
            engine().syncOnce()
            val row = assertNotNull(db.getEntry("/plain.bin"), "the row exists after the refused download")
            assertFalse(row.downloadQuarantined, "the scheme refusal does not quarantine the row")

            engine().syncOnce()
            assertEquals(2, downloadAttempts, "the next pass downloads again: the refusal lifted")
        }

    // #1423 review F1: a cloud-held row (a landed file edited locally, then refused) is re-offered,
    // re-refused and re-stamped on every pass inside its deadline unless the delta-loop skips it on the
    // deadline token, as its plan-limit twin is.
    @Test
    fun `an existing file refused by a scheme refusal is retried after its deadline`() =
        runTest {
            provider.deltaItems = listOf(cloudItem("/existing.txt", size = 3))
            provider.files["/existing.txt"] = "old".toByteArray()
            engine().syncOnce()
            Files.writeString(syncRoot.resolve("existing.txt"), "")
            provider.uploadThrowByPath["/existing.txt"] =
                InsecureShardUrlUploadException("Internxt shard URL is not https; refusing to upload over an unprotected connection")
            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size)
            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size, "the refused content is not retried before its deadline")

            val parts = assertNotNull(db.uploadRefusal("/existing.txt")).split('|', limit = 4)
            assertEquals("insecure_shard_url", parts.last())
            assertTrue(db.markUploadRefused("/existing.txt", "${parts[0]}|${parts[1]}|0|insecure_shard_url", keepCloudBaseline = true))
            provider.uploadThrowByPath.remove("/existing.txt")
            engine().syncOnce()
            assertEquals(2, provider.uploadAttempts.size, "the refusal lifts at the deadline without a change of the file")
        }

    // #1423 review F3: a stamp written before the deadline existed (three segments, the bare message where the
    // token goes) is re-offered once — eligible after the upgrade — and the re-refusal stamps it with the
    // deadline and the token, from which on it holds like any stamped refusal.
    @Test
    fun `a refusal stamped without a deadline is re-offered once and stamped with one`() =
        runTest {
            provider.deltaItems = listOf(cloudItem("/legacy.txt", size = 3))
            provider.files["/legacy.txt"] = "old".toByteArray()
            engine().syncOnce()
            Files.writeString(syncRoot.resolve("legacy.txt"), "content")
            // The shape main wrote before this pull request: mtime|size|message, no deadline, no token.
            db.markUploadRefused(
                "/legacy.txt",
                "1711627200000|7|Internxt shard URL is not https; refusing to upload over an unprotected connection",
                keepCloudBaseline = true,
            )
            provider.uploadThrowByPath["/legacy.txt"] =
                InsecureShardUrlUploadException("Internxt shard URL is not https; refusing to upload over an unprotected connection")

            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size, "the legacy refusal is re-offered once: eligible after the upgrade")
            val parts = assertNotNull(db.uploadRefusal("/legacy.txt")).split('|', limit = 4)
            assertEquals(4, parts.size, "the re-refusal stamps the deadline and the token")
            assertEquals("insecure_shard_url", parts.last())

            engine().syncOnce()
            assertEquals(1, provider.uploadAttempts.size, "and holds until its deadline from then on")
        }

    private fun engine(): SyncEngine =
        SyncEngine(
            provider = provider,
            db = db,
            syncRoot = syncRoot,
            conflictPolicy = ConflictPolicy.KEEP_BOTH,
            reporter = ProgressReporter.Silent,
        )

    private fun cloudItem(
        path: String,
        size: Long = 10,
    ): CloudItem =
        CloudItem(
            id = "id-$path",
            name = path.substringAfterLast("/"),
            path = path,
            size = size,
            isFolder = false,
            modified = null,
            created = null,
            hash = null,
            mimeType = null,
        )
}
