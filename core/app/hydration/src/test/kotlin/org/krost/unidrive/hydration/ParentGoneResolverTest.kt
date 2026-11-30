package org.krost.unidrive.hydration

import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.acknowledgeParentGone
import org.krost.unidrive.sync.acknowledgedParentGone
import org.krost.unidrive.sync.forgetParentGoneAcknowledgement
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1104 (owner decision 2026-11-30: ask the user): `uploads.parent_gone.resolve {folder, action}`.
 * `recreate` makes the cloud folder and offers each refused row once; `keep_local` records an acknowledgement so the folder leaves
 * `uploads.parent_gone` while the rows stay refused and the files stay. Removing the local copies is the client's, not a verb.
 */
class ParentGoneResolverTest {
    private fun HydrationTestEnv.refuse(
        folder: String,
        n: Int,
    ) {
        for (i in 1..n) {
            val path = "$folder/f$i.txt"
            stateDb.insertCreatedRow(path)
            hydration.stateDb.markUploadRefused(path, "5|7|${Long.MAX_VALUE}|parent_gone: $folder", keepCloudBaseline = true)
        }
    }

    private fun HydrationTestEnv.reported(): ParentGoneUploads = hydration.stateDb.parentGoneUploads()

    private suspend fun HydrationTestEnv.resolve(
        folder: String,
        action: ParentGoneAction,
    ) = ParentGoneResolver(hydration).resolve(folder, action)

    @Test
    fun `recreate makes the cloud folder and offers each refused row once`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            env.refuse("/docs", 2)
            env.refuse("/other", 1)

            assertEquals(ParentGoneResolution.Offered(2), env.resolve("/docs", ParentGoneAction.RECREATE))
            advanceUntilIdle()

            assertTrue("/docs" in env.syncEngine.createdFolders(), "the cloud folder is made again: ${env.syncEngine.createdFolders()}")
            assertEquals(listOf("/other"), env.reported().folders.map { it.path }.filter { it == "/other" }, "an unrelated folder keeps its refusal")
        }

    @Test
    fun `keep_local hides the folder from the report and keeps the refusals and the files`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            env.refuse("/docs", 2)
            env.refuse("/photos", 3)

            assertEquals(ParentGoneResolution.Acknowledged(2), env.resolve("/docs", ParentGoneAction.KEEP_LOCAL))

            val gone = env.reported()
            assertEquals(ParentGoneUploads(3, listOf(ParentGoneFolder("/photos", 3))), gone, "the kept-local folder is not reported")
            assertNotNull(env.hydration.stateDb.uploadRefusal("/docs/f1.txt"), "its rows stay refused")
            assertTrue(env.syncEngine.createdFolders().isEmpty(), "nothing is made in the cloud")

            assertEquals(setOf("/docs"), env.hydration.stateDb.acknowledgedParentGone())
        }

    @Test
    fun `an acknowledgement survives a restart of the daemon`() {
        val file = TestScratch.directory("ud-parent-gone-ack").resolve("state.db")
        val first = StateDatabase(file).also { it.initialize() }
        try {
            for (i in 1..2) {
                first.upsertEntry(row("/docs/f$i.txt"))
                first.markUploadRefused("/docs/f$i.txt", "5|7|${Long.MAX_VALUE}|parent_gone: /docs", keepCloudBaseline = true)
            }
            assertEquals(2, first.parentGoneUploads().count)
            first.acknowledgeParentGone("/docs")
            assertEquals(0, first.parentGoneUploads().count)
        } finally {
            first.close()
        }
        val again = StateDatabase(file).also { it.initialize() }
        try {
            assertEquals(setOf("/docs"), again.acknowledgedParentGone())
            assertEquals(0, again.parentGoneUploads().count, "still not reported after the restart")
            assertNotNull(again.uploadRefusal("/docs/f1.txt"), "the rows stayed refused")
            again.forgetParentGoneAcknowledgement("/docs")
            assertEquals(2, again.parentGoneUploads().count, "the folder is reported again once the acknowledgement is dropped")
        } finally {
            again.close()
        }
    }

    private fun row(path: String) =
        SyncEntry(
            path = path, remoteId = null, remoteHash = null, remoteSize = 0, remoteModified = null, localMtime = 5, localSize = 7,
            isFolder = false, isPinned = false, isHydrated = true, lastSynced = Instant.parse("2026-03-28T12:00:00Z"),
        )

    @Test
    fun `a folder that is not refused, or no folder at all, is refused by the verb`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            env.refuse("/docs", 1)

            assertEquals(ParentGoneResolution.NotParentGone, env.resolve("/never", ParentGoneAction.RECREATE))
            assertEquals(ParentGoneResolution.NotParentGone, env.resolve("/never", ParentGoneAction.KEEP_LOCAL))
            assertEquals(ParentGoneResolution.FolderUnknown, env.resolve("docs", ParentGoneAction.RECREATE))
            assertEquals(ParentGoneResolution.FolderUnknown, env.resolve("/", ParentGoneAction.KEEP_LOCAL))
            assertEquals(ParentGoneResolution.FolderUnknown, env.resolve("", ParentGoneAction.KEEP_LOCAL))
            assertTrue(env.syncEngine.createdFolders().isEmpty())
            assertEquals(1, env.reported().count)
        }

    @Test
    fun `recreate after keep_local takes the acknowledgement back`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            env.refuse("/docs", 1)
            env.resolve("/docs", ParentGoneAction.KEEP_LOCAL)
            assertEquals(0, env.reported().count)

            assertEquals(ParentGoneResolution.Offered(1), env.resolve("/docs", ParentGoneAction.RECREATE))

            assertEquals(emptySet(), env.hydration.stateDb.acknowledgedParentGone())
            assertEquals(1, env.reported().count, "the refusal still holds until the offered upload lands, and it is reported again")
            advanceUntilIdle()
        }

    @Test
    fun `the wire replies of the verb`() =
        runTest {
            val env = HydrationTestEnv(recoveryUploadScope = this)
            env.refuse("/docs", 2)
            val ipc = HydrationIpcHandler(env.hydration)

            assertEquals("""{"ok":false,"error":"missing_folder"}""", ipc.handle("c", """{"verb":"uploads.parent_gone.resolve"}"""))
            assertEquals("""{"ok":false,"error":"invalid_action"}""", ipc.handle("c", """{"verb":"uploads.parent_gone.resolve","folder":"/docs","action":"remove"}"""))
            assertEquals("""{"ok":false,"error":"folder_unknown"}""", ipc.handle("c", """{"verb":"uploads.parent_gone.resolve","folder":"docs","action":"recreate"}"""))
            assertEquals("""{"ok":false,"error":"not_parent_gone"}""", ipc.handle("c", """{"verb":"uploads.parent_gone.resolve","folder":"/no","action":"recreate"}"""))
            assertEquals(
                """{"ok":true,"folder":"/docs","action":"keep_local","acknowledged":2}""",
                ipc.handle("c", """{"verb":"uploads.parent_gone.resolve","folder":"/docs","action":"keep_local"}"""),
            )
            assertEquals(
                """{"ok":true,"folder":"/docs","action":"recreate","offered":2}""",
                ipc.handle("c", """{"verb":"uploads.parent_gone.resolve","folder":"/docs","action":"recreate"}"""),
            )
            advanceUntilIdle()
        }
}
