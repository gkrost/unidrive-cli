package org.krost.unidrive.cli

import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.sync.recordPendingWriteSize
import org.krost.unidrive.testing.TestScratch
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1452: doctor's write-upload-failures check on a refused never-uploaded row that open_write stamped
 * with the size of new bytes ([recordPendingWriteSize]). Kept beside [DoctorCommandTest], which is at detekt's class size.
 */
class DoctorRestampedRefusalTest {
    private fun checksOf(
        path: String,
        refusal: String,
    ): List<DoctorCommand.CheckResult> {
        val db = StateDatabase(TestScratch.directory("doctor-restamped").resolve("state.db"))
        try {
            db.initialize()
            db.upsertEntry(
                SyncEntry(
                    path = path,
                    remoteId = null,
                    remoteHash = null,
                    remoteSize = 0L,
                    remoteModified = null,
                    localMtime = Instant.parse("2026-05-17T08:00:00Z").toEpochMilli(),
                    localSize = 0L,
                    isFolder = false,
                    isPinned = false,
                    isHydrated = true,
                    lastSynced = Instant.parse("2026-05-17T08:00:00Z"),
                ),
            )
            db.markUploadFailed(path, Instant.parse("2026-05-17T08:30:00Z"))
            db.markUploadRefused(path, refusal, keepCloudBaseline = true)
            db.recordPendingWriteSize(path, 12L)
            return DoctorCommand().checkWriteUploadFailures(db)
        } finally {
            db.close()
        }
    }

    // The reason is shown for the bytes the refusal was recorded for. open_write stamps a rewritten never-uploaded row with
    // the size of the new bytes, so the reason no longer fits the row; the record itself stays, and with it the row's place
    // among the refusals.
    @Test
    fun `write-upload-failures check keeps a restamped refusal without the reason recorded for the earlier bytes`() {
        val checks = checksOf("/refused.txt", "1747459200000|9|1747459800000|blocked by the parent folder's name")

        val check = checks.single { it.check == "write-upload-failures" }
        assertEquals(DoctorCommand.Severity.WARN, check.severity)
        val refusedLine = check.detail.single { it.contains("/refused.txt") }
        assertTrue("refused by the provider" in refusedLine, refusedLine)
        assertFalse("blocked by the parent folder's name" in refusedLine, refusedLine)
    }

    // The same rule moves a plan refusal: the plan declined the earlier bytes, and new content is a row that waits for its
    // upload like any other, so it warns again instead of informing.
    @Test
    fun `write-upload-failures check counts a plan refusal as a warning again once the row is stamped for other bytes`() {
        val checks = checksOf("/empty.txt", "1747459200000|9|1747459800000|plan_limit: upgrade your plan")

        val warn = checks.single { it.check == "write-upload-failures" }
        assertEquals(DoctorCommand.Severity.WARN, warn.severity)
        assertTrue(warn.detail.any { it.contains("/empty.txt") }, warn.detail.toString())
        assertTrue(checks.none { it.check == "write-upload-plan-refusals" }, checks.toString())
    }
}
