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
        modified: Instant = Instant.parse("2026-07-01T10:00:00.000Z"),
    ) = CloudItem("made-1", name, "/$name", 0, true, modified, null, null, null, parentId = parentId, trashed = trashed)

    private suspend fun poll(
        drive: FakeDrive,
        row: CloudItem?,
        from: String = cursor,
    ): DeltaPage {
        val context = FakeStaging().context().copy(trackedRow = { id -> row?.takeIf { it.id == id } })
        return internxtProviderOn(drive.engine).delta(from, null, context)
    }

    // The same idle folder served by the mock that also answers the trash check (the folder-content endpoint).
    private val served = DriveMock(folderPages = listOf(listOf(folder("made-1", "Made", ROOT))), filePages = listOf(emptyList()))

    private fun servedPoll(
        provider: InternxtProvider,
        row: CloudItem,
        from: String = "2026-10-01T10:00:00.456Z",
    ): DeltaPage = kotlinx.coroutines.runBlocking { provider.delta(from, null, quiet().copy(trackedRow = { id -> row.takeIf { it.id == id } })) }

    private val servedRow = CloudItem("made-1", "Made", "/Made", 0, true, Instant.parse("2026-09-01T10:00:00.123Z"), null, null, null)

    @Test
    fun `an idle poll after a mount-created folder reports no change, poll after poll`() =
        runTest {
            val provider = provider(served.engine)

            val first = servedPoll(provider, servedRow)
            val second = servedPoll(provider, servedRow, from = first.cursor)

            assertEquals(0, first.items.size, "the folder the engine already holds is not a change: ${first.items.map { it.path }}")
            assertEquals(0, second.items.size, "the second idle poll: ${second.items.map { it.path }}")
            assertEquals(first.cursor, second.cursor, "the cursor stays where the engine left it")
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
    fun `a late modification time change inside the rewind window is delivered`() =
        runTest {
            // Same name and parent, updatedAt behind the cursor (another item advanced it); only the mtime differs from the row.
            val touched = poll(drive(made()), tracked(modified = Instant.parse("2026-06-01T10:00:00.000Z")))
            assertEquals(listOf("/Made"), touched.items.map { it.path }, "the mtime the engine holds is older: ${touched.items.map { it.path }}")

            val sameMillis = servedPoll(provider(served.engine), servedRow.copy(modified = Instant.parse("2026-09-01T10:00:00.123999Z")))
            assertEquals(0, sameMillis.items.size, "equal at the engine's millisecond precision is still an echo")
        }

    @Test
    fun `a folder whose trash check failed is checked again on the next poll and its tombstone is delivered`() =
        runTest {
            var down = true
            val drive =
                DriveMock(
                    folderPages = listOf(listOf(folder("d1", "Docs", ROOT))),
                    filePages = listOf(emptyList()),
                    tree = mapOf(ROOT to """{"children":[],"files":[]}"""),
                    contentDown = { down },
                )
            val provider = provider(drive.engine)
            val from = "2026-10-01T10:00:00.456Z"
            val row = CloudItem("d1", "Docs", "/Docs", 0, true, Instant.parse("2026-09-01T10:00:00.123Z"), null, null, null)
            val context = quiet().copy(trackedRow = { id -> row.takeIf { it.id == id } })

            provider.delta(from, null, context)
            down = false
            val second = provider.delta(from, null, context)

            assertTrue(second.items.single { it.id == "d1" }.deleted, "the failed check is retried: ${second.items.map { it.path to it.deleted }}")
        }

    @Test
    fun `a folder the per-poll cap skipped is checked on a later poll, a verified one is not asked again`() =
        runTest {
            val cap = InternxtProvider.MAX_LAGGED_DELETION_PARENTS
            val count = cap + 5
            val empty = """{"children":[],"files":[]}"""
            val drive =
                DriveMock(
                    folderPages = listOf((0 until count).map { folder("d$it", "D$it", "p$it") }),
                    filePages = listOf(emptyList()),
                    tree = (0 until count).associate { "p$it" to if (it < cap) """{"children":[${folder("d$it", "D$it", "p$it")}],"files":[]}""" else empty },
                )
            val provider = provider(drive.engine)
            val from = "2026-10-01T10:00:00.456Z"
            val rows =
                (0 until count).associate {
                    "d$it" to CloudItem("d$it", "D$it", "/P$it/D$it", 0, true, Instant.parse("2026-09-01T10:00:00.123Z"), null, null, null, parentId = "p$it")
                } + (0 until count).associate { "p$it" to CloudItem("p$it", "P$it", "/P$it", 0, true, null, null, null, null) }
            val context = quiet().copy(trackedRow = { id -> rows[id] })

            provider.delta(from, null, context)
            drive.other.clear()
            val second = provider.delta(from, null, context)

            assertEquals(5, drive.other.count { it.contains("/drive/folders/content/") }, "only the skipped parents are asked: ${drive.other}")
            assertEquals(
                (cap until count).map { "d$it" }.toSet(),
                second.items.filter { it.deleted }.map { it.id }.toSet(),
                "the folders the cap skipped are verified and tombstoned: ${second.items.map { it.id to it.deleted }}",
            )
        }

    @Test
    fun `an idle poll asks no folder content for a revision it verified, and no folder meta`() =
        runTest {
            val provider = provider(served.engine)
            servedPoll(provider, servedRow)
            served.other.clear()

            servedPoll(provider, servedRow)

            assertEquals(emptyList(), served.other.toList(), "requests of the second poll besides the listings: ${served.other}")
        }
}
