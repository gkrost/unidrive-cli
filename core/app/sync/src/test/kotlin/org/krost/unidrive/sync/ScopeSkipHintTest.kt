package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.*
import org.krost.unidrive.sync.model.ConflictPolicy
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.*

/**
 * gkrost/unidrive-cli#1030: a scoped run says how many top-level local entries it left outside the scope, so
 * "Reconciled: 0 actions" is not read as "the sync did nothing". If these tests are loosened, the hint can vanish
 * on scoped runs or leak onto unscoped ones silently.
 */
class ScopeSkipHintTest {
    private lateinit var syncRoot: Path
    private lateinit var db: StateDatabase
    private lateinit var provider: FakeCloudProvider

    private class Hints : ProgressReporter by ProgressReporter.Silent {
        val counts = mutableListOf<Int>()
        val order = mutableListOf<String>()

        override fun onActionCount(
            total: Int,
            preFilterTotal: Int,
            filterReason: String?,
        ) {
            order += "actionCount"
        }

        override fun onScopeSkipped(count: Int) {
            counts += count
            order += "scopeSkipped"
        }
    }

    @BeforeTest
    fun setUp() {
        syncRoot = TestScratch.directory("unidrive-scopehint-root")
        db = StateDatabase(TestScratch.directory("unidrive-scopehint-db").resolve("state.db"))
        db.initialize()
        provider = FakeCloudProvider()
        provider.files["/sub/a.txt"] = ByteArray(8)
        provider.deltaItems = listOf(item("/sub", true), item("/sub/a.txt"))
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    private fun item(
        path: String,
        folder: Boolean = false,
    ) = CloudItem(
        id = "id-$path",
        name = path.substringAfterLast("/"),
        path = path,
        size = if (folder) 0 else 8,
        isFolder = folder,
        modified = Instant.parse("2026-03-28T12:00:00Z"),
        created = Instant.parse("2026-03-28T12:00:00Z"),
        hash = if (folder) null else "hash-$path",
        mimeType = null,
    )

    private fun engine(
        reporter: ProgressReporter,
        scope: List<String>,
    ) = SyncEngine(
        provider = provider,
        db = db,
        syncRoot = syncRoot,
        conflictPolicy = ConflictPolicy.KEEP_BOTH,
        reporter = reporter,
        syncPaths = scope,
        standingScope = scope,
    )

    private fun outsideScope(files: Int) {
        for (i in 1..files) Files.write(syncRoot.resolve("out$i.txt"), ByteArray(4))
    }

    @Test
    fun a_scoped_run_reports_the_local_files_outside_its_scope() =
        runTest {
            outsideScope(3)
            val hints = Hints()
            engine(hints, listOf("/sub")).syncOnce()
            assertEquals(listOf(3), hints.counts)
        }

    @Test
    fun an_out_of_scope_folder_counts_as_one_entry_and_is_not_walked() =
        runTest {
            Files.createDirectories(syncRoot.resolve("other/deep"))
            Files.write(syncRoot.resolve("other/deep/x.txt"), ByteArray(4))
            Files.write(syncRoot.resolve("other/y.txt"), ByteArray(4))
            val hints = Hints()
            engine(hints, listOf("/sub")).syncOnce()
            assertEquals(listOf(1), hints.counts)
        }

    @Test
    fun an_unscoped_run_gives_no_scope_hint() =
        runTest {
            outsideScope(3)
            val hints = Hints()
            engine(hints, emptyList()).syncOnce()
            assertEquals(emptyList(), hints.counts)
        }

    @Test
    fun a_scoped_run_with_nothing_outside_the_scope_gives_no_hint() =
        runTest {
            val hints = Hints()
            engine(hints, listOf("/sub")).syncOnce()
            assertEquals(emptyList(), hints.counts)
        }

    @Test
    fun the_scope_hint_comes_right_after_the_action_count() =
        runTest {
            outsideScope(2)
            val hints = Hints()
            engine(hints, listOf("/sub")).syncOnce()
            assertEquals(listOf("actionCount", "scopeSkipped"), hints.order)
        }
}
