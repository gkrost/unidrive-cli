package org.krost.unidrive.hydration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * gkrost/universal-drive-core#1385: the delete of a never-uploaded row asks the provider to abandon the upload of the new file at
 * its path (OneDrive: cancel the session and remove the empty item it reserved). The abandon is keyed by the path alone, so it
 * must never run while an upload that is not this row's still works at that path, and never before a cancelled upload of this
 * row has stopped writing to the cloud.
 * 1. A file renamed while its upload runs: the slot follows the rename, the running attempt still uploads to the old path. A
 *    new file at the old path is not deleted from under it: busy, nothing abandoned.
 * 2. Paused, the delete cancels the file's waiting upload (test drive 3) and waits for it to stop before the abandon, so a session
 *    create already on the wire is on record when the provider looks.
 * 3. The wait for the cancelled upload is bounded: a cleanup that does not end (a stalled subscriber) answers busy, nothing is
 *    abandoned, and the delete goes through when asked again after the upload stopped.
 */
class HydrationAbandonUploadRaceTest {
    private class Recording(
        val mem: MemProvider = MemProvider(),
    ) : CloudProvider by mem {
        val events = mutableListOf<String>()

        // When set, an upload records its start, waits to be cancelled, and records its end only after a suspension.
        var holdUntilCancelled = false

        // When set, the cancelled upload's cleanup waits for it (a stalled event subscriber behind the worker's last emit).
        var cleanupGate: CompletableDeferred<Unit>? = null

        override suspend fun upload(
            localPath: Path,
            remotePath: String,
            existingRemoteId: String?,
            ifMatchETag: String?,
            onProgress: ((Long, Long) -> Unit)?,
        ): CloudItem {
            if (!holdUntilCancelled) return mem.upload(localPath, remotePath, existingRemoteId, ifMatchETag, onProgress)
            events += "upload started at $remotePath"
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleanupGate?.await()
                    yield()
                    events += "upload ended at $remotePath"
                }
            }
        }

        override suspend fun abandonNewUpload(remotePath: String) {
            events += "abandon $remotePath"
        }
    }

    private fun kotlinx.coroutines.test.TestScope.env(provider: CloudProvider): Triple<HydrationImpl, StateDatabase, org.krost.unidrive.engine.MountHost> {
        val db = StateDatabase(TestScratch.directory("ud-1385-db").resolve("state.db"), inMemory = true).also { it.initialize() }
        val engine =
            testHost(
                provider = provider,
                db = db,
                syncRoot = TestScratch.directory("ud-1385-root"),
                cacheRoot = TestScratch.directory("ud-1385-cache"),
            )
        return Triple(HydrationImpl(engine, db, recoveryUploadScope = this), db, engine)
    }

    private suspend fun HydrationImpl.writeNew(path: String): Path {
        val created = assertIs<CreateResult.Ok>(create("conn", "h-$path", path))
        Files.writeString(created.cachePath, "bytes of $path")
        openForWrite("conn", "h-$path", path, created.cachePath)
        closeHandle("conn", "h-$path")
        return created.cachePath
    }

    // A never-uploaded row at [path] with a cache copy and no upload of its own yet.
    private fun seedPending(db: StateDatabase, engine: org.krost.unidrive.engine.MountHost, path: String) {
        val cache = engine.resolveCachePath(path)
        Files.createDirectories(cache.parent)
        Files.writeString(cache, "other bytes")
        db.upsertEntry(
            SyncEntry(
                path = path,
                remoteId = null,
                remoteHash = null,
                remoteSize = 0L,
                remoteModified = null,
                localMtime = Instant.now().toEpochMilli(),
                localSize = 11L,
                isFolder = false,
                isPinned = false,
                isHydrated = true,
                lastSynced = Instant.now(),
            ),
        )
    }

    @Test
    fun `a delete at a path a renamed file's upload still runs at answers busy and abandons nothing`() =
        runTest {
            val provider = Recording().apply { mem.uploadGate = CompletableDeferred() }
            val (hydration, db, engine) = env(provider)
            hydration.writeNew("/p.bin")
            runCurrent() // the upload of /p.bin waits in the provider

            assertEquals(RenameResult.Ok, hydration.rename("/p.bin", "/q.bin"))
            seedPending(db, engine, "/p.bin") // a new file at the old name, no upload of its own yet

            assertEquals(UnlinkResult.Busy, hydration.unlink("/p.bin"), "the upload running at /p.bin is not this row's")
            assertEquals(emptyList(), provider.events.filter { it.startsWith("abandon") }, "nothing of the running upload is abandoned")
            assertNotNull(db.getEntry("/p.bin"))

            provider.mem.uploadGate!!.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `a paused delete waits for the cancelled upload to stop before it abandons it`() =
        runTest {
            val provider = Recording().apply { holdUntilCancelled = true }
            val (hydration, _, engine) = env(provider)
            hydration.writeNew("/new.bin")
            runCurrent()
            assertEquals(listOf("upload started at /new.bin"), provider.events)
            MountEngine.over(engine).pause.pause("test", auto = false)

            assertEquals(UnlinkResult.Ok, hydration.unlink("/new.bin"))

            assertEquals(
                listOf("upload started at /new.bin", "upload ended at /new.bin", "abandon /new.bin"),
                provider.events,
                "the abandon looks only after the cancelled upload stopped",
            )
        }

    @Test
    fun `a paused delete whose cancelled upload does not stop answers busy and abandons nothing`() =
        runTest {
            val provider = Recording().apply { holdUntilCancelled = true; cleanupGate = CompletableDeferred() }
            val (hydration, db, engine) = env(provider)
            hydration.writeNew("/new.bin")
            runCurrent()
            MountEngine.over(engine).pause.pause("test", auto = false)

            assertEquals(UnlinkResult.Busy, hydration.unlink("/new.bin"), "the wait is bounded")
            assertEquals(emptyList(), provider.events.filter { it.startsWith("abandon") }, "nothing is abandoned while the upload may still record its session")
            assertNotNull(db.getEntry("/new.bin"))

            provider.cleanupGate!!.complete(Unit)
            advanceUntilIdle()
            assertEquals(UnlinkResult.Ok, hydration.unlink("/new.bin"), "asked again once the upload stopped")
            assertEquals(listOf("abandon /new.bin"), provider.events.filter { it.startsWith("abandon") })
        }
}
