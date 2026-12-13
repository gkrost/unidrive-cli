package org.krost.unidrive.hydration

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.auth.CredentialSeal
import org.krost.unidrive.auth.OwnerOnlyFileProtector
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * gkrost/unidrive-cli#1330: every event sequence (up to three events) of a sealed two-item sweep, replayed against the real
 * handler, sweep store and released-hold bar on one fake clock, checked after each event against a model: the bar shows
 * the sweep exactly while it is live and has items it can still run, and then `remaining` is that number.
 * gkrost/unidrive-cli#1347: the sequences run through a restart (`RESTART`) as well — the resumed sweep's bar comes
 * back over exactly the items it can still run, as the stored record says them, and a wait (`WAIT`, two thirds of the
 * quiet window) lets the clock run, so the resumed bar must end with the stored quiet window, as the sweep does.
 */
class DeleteSweepBarModelTest {
    private val dirs = mutableListOf<Path>()

    /**
     * The store's at-rest seal. The model checks the bar, not the seal, and every sequence writes the record several
     * times. Through the platform's keyed protector the test took 48-60 s of its 60 s budget on Windows (thread dumps sit
     * mostly in the guard that reads the previous record before each write, some in DPAPI); with this one it takes
     * 11-19 s (gkrost/universal-drive-core#1502). The owner-only file protector is what a host without a platform store
     * uses, so the record is still written and reloaded (`RESTART`); the platform seal is covered by
     * `DeleteSweepAuthorizationsTest`.
     */
    private val atRest = OwnerOnlyFileProtector

    @AfterTest
    fun tearDown() {
        dirs.forEach { it.toFile().deleteRecursively() }
        CredentialSeal.clear()
    }

    private enum class Event(val terminal: Boolean = false) {
        OK_A, OK_B, FAIL_A, FAIL_B, REFUSE_A, REFUSE_B, RESTART, WAIT,
        CANCEL(terminal = true), EXPIRE(terminal = true), PAGE_AFTER_SEAL(terminal = true), REPLACING_BEGIN(terminal = true),
    }

    private fun sequences(depth: Int): List<List<Event>> {
        val out = mutableListOf<List<Event>>()
        fun grow(prefix: List<Event>) {
            if (prefix.isNotEmpty()) out += prefix
            if (prefix.size == depth || prefix.lastOrNull()?.terminal == true) return
            Event.entries.forEach { grow(prefix + it) }
        }
        grow(emptyList())
        return out
    }

    private fun item(path: String) = """{"op":"unlink","path":"$path"}"""

    private fun hashOf(vararg items: String) = DeleteSweepAuthorizations.itemsHashOf(items.map { Json.parseToJsonElement(it) })

    @Test
    fun `every_event_sequence_of_a_two_item_sweep_keeps_the_bar_equal_to_what_the_sweep_can_still_run`() = runTest {
        val env = HydrationTestEnv()
        for ((run, events) in sequences(depth = 3).withIndex()) {
            var now = 1_000_000L
            var progress = DeleteSweepProgress(nowMs = { now })
            val record = TestScratch.directory("delete-sweep-bar-model").also(dirs::add).resolve("deletes.sweep")
            var store = DeleteSweepAuthorizations(record, deleteSweep = progress, nowMs = { now }, sealer = atRest)
            var h = HydrationIpcHandler(env.hydration, deleteSweep = progress, sweeps = store, markedDeleteNeedsSweep = true)
            val a = "/m$run-a.txt"
            val b = "/m$run-b.txt"
            val begin = h.handle("conn", """{"verb":"deletes.sweep_begin","count":2,"items_hash":"${hashOf(item(a), item(b))}"}""")
            val sweepId = Json.parseToJsonElement(begin).jsonObject.getValue("sweep_id").jsonPrimitive.content
            h.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[${item(a)},${item(b)}]}""")

            var live = true
            val runnable = mutableSetOf(a, b)
            // The sweep's quiet stamp: the seal, then every delete that landed (never a failure or a refusal).
            var lastLanded = now
            suspend fun delete(path: String, row: String) {
                env.stateDb.insertUnhydratedEntry(path, remoteSize = 5, isFolder = row == "folder")
                env.providerForTest.deleteFailure = if (row == "failing") java.io.IOException("the provider answered 500 (model)") else null
                h.handle("conn", """{"verb":"hydration.unlink","path":"$path","sweep_id":"$sweepId"}""")
                env.providerForTest.deleteFailure = null
            }
            for ((step, event) in events.withIndex()) {
                fun landed(path: String) {
                    if (live && path in runnable) lastLanded = now
                    runnable -= path
                }
                when (event) {
                    Event.OK_A -> delete(a, "file").also { landed(a) }
                    Event.OK_B -> delete(b, "file").also { landed(b) }
                    Event.FAIL_A -> delete(a, "failing").also { runnable -= a }
                    Event.FAIL_B -> delete(b, "failing").also { runnable -= b }
                    Event.REFUSE_A -> delete(a, "folder")
                    Event.REFUSE_B -> delete(b, "folder")
                    Event.RESTART -> {
                        // gkrost/unidrive-cli#1347: the daemon restarts over the same stored sweep; a new runtime
                        // (bar, store and handler — one of each per process, as `daemon run` wires them) resumes it,
                        // and the bar comes back only through the resumed sweep itself.
                        progress = DeleteSweepProgress(nowMs = { now })
                        store = DeleteSweepAuthorizations(record, deleteSweep = progress, nowMs = { now }, sealer = atRest)
                        h = HydrationIpcHandler(env.hydration, deleteSweep = progress, sweeps = store, markedDeleteNeedsSweep = true)
                    }
                    Event.WAIT -> now += DeleteSweepProgress.SWEEP_QUIET_MS * 2 / 3
                    Event.CANCEL -> h.handle("conn", """{"verb":"deletes.sweep_cancel","sweep_id":"$sweepId"}""")
                    Event.EXPIRE -> {
                        now += DeleteSweepProgress.SWEEP_QUIET_MS + 1
                        h.handle("conn", """{"verb":"hydration.unlink","path":"$a","sweep_id":"$sweepId"}""")
                    }
                    Event.PAGE_AFTER_SEAL -> h.handle("conn", """{"verb":"deletes.sweep_add","sweep_id":"$sweepId","items":[${item(a)}]}""")
                    Event.REPLACING_BEGIN -> h.handle("conn", """{"verb":"deletes.sweep_begin","count":1,"items_hash":"${hashOf(item(a))}"}""")
                }
                if (event.terminal || now - lastLanded > DeleteSweepProgress.SWEEP_QUIET_MS) live = false
                val at = "after ${events.take(step + 1)}"
                val bar = progress.snapshot()
                if (!live || runnable.isEmpty()) {
                    assertNull(bar, "$at: the sweep can run nothing, so there is no bar")
                } else {
                    assertEquals(sweepId to runnable.size, bar?.let { it.sweepId to it.remaining }, "$at: the bar is the sweep and counts what it can still run")
                }
            }
        }
    }
}
