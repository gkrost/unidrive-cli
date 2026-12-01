package org.krost.unidrive.internxt

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CloudItem
import org.krost.unidrive.DeltaPage
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1156: a poll asks for the rows changed since the stored cursor minus a rewind window, and the cursor
 * is the newest `updatedAt` seen. After one folder is made through the mount, that folder is the newest row: the cursor
 * rests on its `updatedAt`, the rewound window always contains it, and every idle poll delivered it again ("Delta: 1
 * items") plus a folder-content request for the trash check. A folder the engine already tracks as it is, at an
 * `updatedAt` no newer than the cursor, is no change.
 */
class InternxtIdlePollFolderEchoTest {
    private val madeAt = fakeAt("12:54:46")

    // The cursor the first poll left: the folder's own updatedAt, as the provider writes it.
    private val cursor = "2026-07-28T12:54:46.000Z"

    private fun made(
        name: String = "Made",
        parent: String = "root",
        updatedAt: Instant = madeAt,
        status: String = "EXISTS",
    ) = FakeFolder("made-1", name, parent, updatedAt, status)

    private fun drive(vararg folders: FakeFolder) = FakeDrive(folders.toList(), emptyList(), pageSize = 100)

    private fun tracked(
        name: String = "Made",
        parentId: String? = null,
        trashed: Boolean = false,
    ) = CloudItem("made-1", name, "/$name", 0, true, null, null, null, null, parentId = parentId, trashed = trashed)

    private suspend fun poll(
        drive: FakeDrive,
        row: CloudItem?,
        from: String = cursor,
    ): DeltaPage {
        val context = FakeStaging().context().copy(trackedRow = { id -> row?.takeIf { it.id == id } })
        return internxtProviderOn(drive.engine).delta(from, null, context)
    }

    @Test
    fun `an idle poll after a mount-created folder reports no change, poll after poll`() =
        runTest {
            val drive = drive(made())

            val first = poll(drive, tracked())
            val second = poll(drive, tracked(), from = first.cursor)

            assertEquals(0, first.items.size, "the folder the engine already holds is not a change: ${first.items.map { it.path }}")
            assertEquals(0, second.items.size, "the second idle poll: ${second.items.map { it.path }}")
            assertEquals(cursor, second.cursor, "the cursor stays where the engine left it")
            assertTrue(second.complete)
        }

    @Test
    fun `a real remote change to the folder is still reported`() =
        runTest {
            val newer = madeAt.plusSeconds(30)

            val renamed = poll(drive(made(name = "Renamed", updatedAt = newer)), tracked())
            assertEquals(listOf("/Renamed"), renamed.items.map { it.path }, "renamed after the cursor")

            val seamRename = poll(drive(made(name = "Renamed")), tracked())
            assertEquals(listOf("/Renamed"), seamRename.items.map { it.path }, "renamed, updatedAt not past the cursor: the row disagrees with the engine's")

            val moved = poll(drive(FakeFolder("other", "Other", "root", fakeAt("10:00:00")), made(parent = "other")), tracked())
            assertTrue(moved.items.any { it.id == "made-1" && it.path == "/Other/Made" }, "moved: ${moved.items.map { it.path }}")

            val trashed = poll(drive(made(updatedAt = newer, status = "TRASHED")), tracked())
            assertTrue(trashed.items.any { it.id == "made-1" && it.deleted }, "trashed: ${trashed.items}")

            val touched = poll(drive(made(updatedAt = newer)), tracked())
            assertEquals(listOf("/Made"), touched.items.map { it.path }, "a row past the cursor is delivered, as it was")

            val unknown = poll(drive(made()), null)
            assertEquals(listOf("/Made"), unknown.items.map { it.path }, "a folder the engine has no row for is new")
        }

    @Test
    fun `an idle poll asks only the two change listings, no folder content and no folder meta`() =
        runTest {
            val drive = drive(made())

            poll(drive, tracked())

            assertEquals(
                setOf("GET /drive/folders/sync", "GET /drive/files/sync"),
                drive.requests.toSet(),
                "requests of the poll: ${drive.requests}",
            )
        }
}
