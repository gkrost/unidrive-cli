package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.sync.SafeguardTripped.Kind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * gkrost/unidrive-cli#1029: a small tree could be wiped end to end with no safeguard tripping (the percentage axis lets 10
 * deletes through, the subtree axis skipped every root-level file). One test per invariant; if one is removed or loosened, a
 * bidirectional sync over an emptied sync_root deletes the remote again without asking.
 */
class DeleteMajoritySafeguardTest : DeleteSafeguardFixture() {
    private val threeFiles = listOf("/Docs/a.txt", "/Docs/b.txt", "/c.txt")

    @Test
    fun majority_trips_when_two_of_three_tracked_rows_would_be_deleted() =
        runTest {
            trackedKeeping(threeFiles, kept = 1)
            val ex = assertFailsWith<SafeguardTrippedException> { engine(maxDeletePercentage = 50).syncOnce() }
            assertEquals(SafeguardTripped(Kind.DELETE_MAJORITY, 2, 3, 50, null, syncRoot.toString()), ex.trip)
        }

    @Test
    fun a_single_delete_of_a_one_row_tree_passes() =
        runTest {
            trackedKeeping(listOf("/only.txt"), kept = 0)
            engine(maxDeletePercentage = 50, maxDeleteAbsolute = 50, maxDeletePerSubtreePercent = 80).syncOnce()
            assertEquals(listOf("/only.txt"), provider.deletedPaths)
        }

    @Test
    fun root_level_files_are_one_group_on_the_subtree_axis() =
        runTest {
            // 5 files at the root (all deleted) beside 20 kept under /Other: 5 of 25 is no majority, but all of the root group.
            trackedKeeping((0 until 20).map { "/Other/f-$it.txt" } + (0 until 5).map { "/root-$it.txt" }, kept = 20)
            val ex = assertFailsWith<SafeguardTrippedException> { engine(maxDeletePerSubtreePercent = 80).syncOnce() }
            assertEquals(SafeguardTripped(Kind.DELETE_SUBTREE, 5, 5, 80, "/", syncRoot.toString()), ex.trip)
        }

    @Test
    fun max_delete_percentage_zero_leaves_the_majority_rule_on() =
        runTest {
            // Owner decision 2026-11-29: only max_delete_majority = false switches the rule off.
            trackedKeeping(threeFiles, kept = 1)
            val ex = assertFailsWith<SafeguardTrippedException> { engine(maxDeletePercentage = 0).syncOnce() }
            assertEquals(Kind.DELETE_MAJORITY, ex.trip.kind)
        }

    @Test
    fun the_majority_rule_holds_when_the_percentage_cap_is_100() =
        runTest {
            trackedKeeping(threeFiles, kept = 1)
            val ex = assertFailsWith<SafeguardTrippedException> { engine(maxDeletePercentage = 100).syncOnce() }
            assertEquals(Kind.DELETE_MAJORITY, ex.trip.kind)
        }

    @Test
    fun max_delete_majority_false_disables_the_majority_rule() =
        runTest {
            trackedKeeping(threeFiles, kept = 1)
            engine(maxDeletePercentage = 50, maxDeleteMajority = false).syncOnce()
            assertEquals(setOf("/Docs/b.txt", "/c.txt"), provider.deletedPaths.toSet())
        }

    @Test
    fun the_majority_rule_is_not_repeated_when_the_percentage_axis_trips() =
        runTest {
            ninetyNineOfOneHundred()
            val trips = mutableListOf<Kind>()
            val reporter =
                object : ProgressReporter by ProgressReporter.Silent {
                    override fun onSafeguard(
                        trip: SafeguardTripped,
                        deferred: Boolean,
                    ) {
                        trips += trip.kind
                    }
                }
            engine(reporter = reporter, maxDeletePercentage = 50).syncOnce(reason = SyncReason.WATCH_POLL)
            assertEquals(listOf(Kind.DELETE_PERCENTAGE), trips)
        }

    @Test
    fun a_minority_delete_passes_every_axis() =
        runTest {
            // 4 of 10 root files: under half, under the percentage, the absolute and the root group's 80 %.
            trackedKeeping((0 until 10).map { "/f-$it.txt" }, kept = 6)
            engine(maxDeletePercentage = 50, maxDeleteAbsolute = 50, maxDeletePerSubtreePercent = 80).syncOnce()
            assertEquals(4, provider.deletedPaths.size)
        }
}
