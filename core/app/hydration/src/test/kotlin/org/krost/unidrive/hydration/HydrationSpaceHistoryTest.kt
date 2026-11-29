package org.krost.unidrive.hydration

import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.InsufficientLocalSpaceException
import org.krost.unidrive.InsufficientRemoteSpaceException
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.telemetry.HistoryQuery
import org.krost.unidrive.telemetry.TransferHistory
import org.krost.unidrive.telemetry.TransferResult
import org.krost.unidrive.telemetry.TransferRow
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1091: both typed space refusals reach the history as the same error class
 * (`UploadDeferredForSpaceException`), so the row carries the refusal's token as its own member: a client tells a full cloud
 * from a short staging volume without reading the message.
 */
class HydrationSpaceHistoryTest {
    private val dir = TestScratch.directory("ud-space-history")
    private val history: TransferHistory = TransferHistory.open("p1", dir.resolve("telemetry.db"))

    @AfterTest
    fun tearDown() {
        history.close()
        runCatching { dir.toFile().deleteRecursively() }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.failedUploadRow(failure: Exception): TransferRow {
        val provider = MemProvider().apply { uploadFailure = failure }
        val db = StateDatabase(dir.resolve("state.db"), inMemory = true).also { it.initialize() }
        val engine =
            SyncEngine(provider = provider, db = db, syncRoot = TestScratch.directory("ud-space-root"), cacheRoot = TestScratch.directory("ud-space-cache"))
        val hydration = HydrationImpl(engine, db, recoveryUploadScope = this, maxUploadAttempts = 3, uploadRetryDelaysMs = listOf(1_000L, 1_000L), history = history)
        val created = assertIs<CreateResult.Ok>(hydration.create("conn", "h1", "/big.bin"))
        Files.writeString(created.cachePath, "bytes")
        assertIs<OpenResult.Ok>(hydration.openForWrite("conn", "h1", "/big.bin", created.cachePath))
        advanceUntilIdle()
        assertTrue(history.flush())
        return history.openReader().use { it.query(HistoryQuery(results = setOf(TransferResult.FAILED), limit = HistoryQuery.MAX_LIMIT)).rows.single() }
    }

    @Test
    fun `a remote space refusal's history row carries space_reason remote_space`() = runTest {
        val row = failedUploadRow(InsufficientRemoteSpaceException("Max space used"))

        assertEquals("UploadDeferredForSpaceException", row.errorClass)
        assertEquals("remote_space", row.spaceReason)
    }

    @Test
    fun `a local space refusal's history row carries space_reason local_space`() = runTest {
        val row = failedUploadRow(InsufficientLocalSpaceException("no room to stage", requiredBytes = 10, usableBytes = 1))

        assertEquals("UploadDeferredForSpaceException", row.errorClass)
        assertEquals("local_space", row.spaceReason)
    }
}
