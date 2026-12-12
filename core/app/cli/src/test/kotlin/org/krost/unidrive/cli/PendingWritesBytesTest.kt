package org.krost.unidrive.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.hydration.CreateResult
import org.krost.unidrive.hydration.HydrationImpl
import org.krost.unidrive.hydration.OpenResult
import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1452: `uploads.bytes` of `status --pending --json` is the local size state.db records for the waiting rows
 * (`docs/dev/specs/pending-writes-report.md`). A file written through the mount carried its create-time size 0 until its upload
 * landed, so a profile whose daemon stopped with that upload waiting answered 0 bytes for it. The row takes the copy's size when
 * the write is admitted. The file goes through the mount's real create and open_write; the upload is held inside the provider
 * until the daemon's scope ends, which is what a stop leaves: a waiting row.
 */
class PendingWritesBytesTest {
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("pending-writes-bytes")
        ProfileRemoveHooks.cacheRoot = { dir.resolve("cache") }
        Files.writeString(
            dir.resolve("config.toml"),
            "[general]\ndefault_profile = \"lo\"\n\n[providers.lo]\ntype = \"localfs\"\nmode = \"mount\"\nroot_path = \"/x\"\n",
        )
    }

    @AfterTest
    fun tearDown() {
        ProfileRemoveHooks.cacheRoot = { SyncEngine.defaultHydrationCacheRoot() }
        dir.toFile().deleteRecursively()
    }

    /** The shared fake, whose every upload waits for [release] before it stores anything. */
    private class HeldUploadProvider(private val fake: FakeCloudProvider) : CloudProvider by fake {
        val release = CompletableDeferred<Unit>()

        override suspend fun upload(
            localPath: Path,
            remotePath: String,
            existingRemoteId: String?,
            ifMatchETag: String?,
            onProgress: ((Long, Long) -> Unit)?,
        ): CloudItem {
            release.await()
            return fake.upload(localPath, remotePath, existingRemoteId, ifMatchETag, onProgress)
        }
    }

    @Test
    fun `status pending json answers the bytes of a file written through the mount while its upload waits`() =
        runTest {
            val provider = HeldUploadProvider(FakeCloudProvider())
            val stateDb = dir.resolve("lo").resolve("state.db")
            Files.createDirectories(stateDb.parent)
            val db = StateDatabase(stateDb).also { it.initialize() }
            val engine =
                SyncEngine(
                    provider = provider,
                    db = db,
                    syncRoot = dir.resolve("root"),
                    cacheRoot = dir.resolve("cache"),
                    cacheKey = "lo",
                )
            // The daemon's upload scope: ending it is the daemon's stop.
            val daemon = CoroutineScope(coroutineContext + Job())
            val hydration = HydrationImpl(engine, db, recoveryUploadScope = daemon, uploadStallTimeoutMs = 0)
            val created = assertIs<CreateResult.Ok>(hydration.create("conn", "h-c", "/big.bin"))
            val bytes = ByteArray(123_456)
            Files.write(created.cachePath, bytes)
            hydration.closeHandle("conn", "h-c")
            val opened = hydration.openForWrite("conn", "h-w", "/big.bin", created.cachePath, baseEtag = null)
            assertTrue(opened is OpenResult.Ok, "the write is admitted: $opened")
            hydration.closeHandle("conn", "h-w")
            advanceUntilIdle()
            assertEquals(1, hydration.uploadHealth().inFlight, "precondition: the upload is held inside the provider")
            daemon.cancel()
            advanceUntilIdle()
            db.close()

            val report = PendingWritesReport.read(dir, "lo", ProfileLockHolder.NONE)

            assertEquals("ok", report.getValue("answer").jsonPrimitive.content, "$report")
            val uploads = report.getValue("uploads").jsonObject
            assertEquals(1, uploads.getValue("count").jsonPrimitive.int, "$report")
            assertEquals(bytes.size.toLong(), uploads.getValue("bytes").jsonPrimitive.long, "$report")
            assertFalse(provider.release.isCompleted, "nothing was uploaded while the report was read")
        }
}
