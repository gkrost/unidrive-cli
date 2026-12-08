package org.krost.unidrive.hydration

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * The whole-sweep progress of a released delete hold (gkrost/unidrive-cli#851). When the client releases a hold, it
 * drains the held set by sending the deletes over the write verbs, each marked with the hold's size (`sweep_total`):
 * the count the mount publishes only goes down, so a client that joins late cannot show "remaining of total", an ETA,
 * or whether a bar from an earlier sweep is still the same one. The daemon tracks what the marks tell it and answers
 * from [snapshot]: the size the sweep started with, what is still owed, when the first delete landed, and a sweep id
 * that changes with every new sweep. Counts only, no paths — the held record is counts-only by design,
 * and this status sits where other programs read it.
 *
 * The tracker counts the ops the client counts: one marked `hydration.unlink` or `hydration.rmdir` (recursive or not)
 * is one item. A marked delete that answers an error stays owed; the client retries it, and its later completion
 * decrements. A sealed sweep (gkrost/unidrive-cli#798, deletes under a `sweep_id`) follows its items instead
 * (gkrost/unidrive-cli#1330): a refusal that gave its item back stays owed, an item that stays spent without landing
 * (a provider failure) is counted off at once ([completed] with `landed = false`), and a sweep that is dropped
 * (cancelled, replaced, mismatched, expired) takes its bar with it ([dropped]). Its completions count by its
 * `sweep_id`, never by a mark's total (gkrost/unidrive-cli#1347 — a resumed sweep's bar holds only the items it can
 * still run, which no mark repeats); the bar a bare `sweep_total` mark declares is the unmarked path's own, so an
 * ordinary delete beside a sealed sweep cannot count off the approved sweep. A sweep whose deletes stop landing is cleared after [SWEEP_QUIET_MS] (a big subtree rmdir can occupy the
 * engine for minutes, gkrost/unidrive-cli#634, so the window is generous like the outcome table's TTL) — the fields
 * then read as absent, the same as after the last item landed. Thread-safe: the IPC handlers and the status reply run
 * on different pools.
 */
class DeleteSweepProgress(private val nowMs: () -> Long = System::currentTimeMillis) {
    /**
     * One sweep as the status reports it, present only while the sweep is under way. This is the `delete_sweep`
     * object of `daemon.status`: counts only, no paths, like every shared record of the held deletes. It renders
     * itself, rather than beside the cli status builders, to keep that file's function budget free.
     */
    data class Snapshot(
        val sweepId: String,
        val total: Int,
        val remaining: Int,
        val startedAtMs: Long,
    ) {
        fun toJson(): JsonObject =
            buildJsonObject {
                put("sweep_id", sweepId)
                put("total", total)
                put("remaining", remaining)
                put("started_at_ms", startedAtMs)
            }
    }

    private class Sweep(
        val sweepId: String,
        // gkrost/unidrive-cli#1347: true for the bar a bare `sweep_total` mark declared (no sweep_id). Its completions
        // match it by total; a sealed sweep's bar is matched by its sweep_id, so a mark never counts off that one.
        val declared: Boolean,
        val total: Int,
        var remaining: Int,
        val startedAtMs: Long,
        var lastActivityAtMs: Long,
    )

    private var active: Sweep? = null

    /**
     * A request marked `sweep_total` arrived. The first mark of a sweep starts it; a repeat of the same total (the
     * client re-declares on the ops it sent later, or after its own restart) keeps the sweep with its counted
     * completions; a different total is a new hold — a new sweep with a new id and a full remaining. The keep and the
     * start concern the mark's own bar only (gkrost/unidrive-cli#1347): a mark never keeps or counts off a sealed
     * sweep's bar, whatever total it carries.
     */
    @Synchronized
    fun declared(total: Int) {
        if (total <= 0) return
        val now = nowMs()
        val current = live(now)
        if (current != null && current.declared && current.total == total) {
            current.lastActivityAtMs = now
            return
        }
        active = Sweep(UUID.randomUUID().toString(), declared = true, total, remaining = total, startedAtMs = now, lastActivityAtMs = now)
    }

    /**
     * gkrost/unidrive-cli#798: a held-delete sweep was sealed (`deletes.sweep_add` completed the approved list): the
     * sweep starts here with the BEGIN's `sweep_id` (not a fresh UUID) and the approved count, so the status bar is the
     * sweep the user approved. A landing delete counts off through [completed] with the same `sweep_id`. The restart
     * starts a resumed sealed sweep's bar here too (gkrost/unidrive-cli#1347), over the items it can still run, with
     * [lastActivityAtMs] the sweep's stored quiet stamp: the restart does not reset the window, so the bar ends with it.
     */
    @Synchronized
    fun beginSealed(
        sweepId: String,
        total: Int,
        lastActivityAtMs: Long = nowMs(),
    ) {
        if (total <= 0) return
        active = Sweep(sweepId, declared = false, total, remaining = total, startedAtMs = nowMs(), lastActivityAtMs = lastActivityAtMs)
    }

    /**
     * A delete marked [total] without a `sweep_id` answered ok: one op off the bar that mark declared, and the
     * sweep's quiet window restarts. A delete of a different total belongs to an earlier hold (it was in flight when
     * the next hold was declared) and counts nothing. It never counts off a sealed sweep's bar
     * (gkrost/unidrive-cli#1347), whatever total the mark repeats — that one counts by `sweep_id` below.
     */
    @Synchronized
    fun completed(total: Int) {
        val now = nowMs()
        val current = live(now)?.takeIf { it.declared && it.total == total } ?: return
        current.lastActivityAtMs = now
        current.remaining -= 1
        if (current.remaining <= 0) active = null
    }

    /**
     * A delete under the sealed sweep [sweepId] counted off: one op, matched by the sweep's id and by nothing else
     * (gkrost/unidrive-cli#1347 — the bar's total is the sweep's own count, or, after a restart, only the items it
     * can still run, which no mark repeats). `landed = false` (gkrost/unidrive-cli#1330) for an item that stays
     * spent without landing: it counts off but restarts no quiet window.
     */
    @Synchronized
    fun completed(
        sweepId: String,
        landed: Boolean = true,
    ) {
        val now = nowMs()
        val current = live(now)?.takeIf { it.sweepId == sweepId } ?: return
        if (landed) current.lastActivityAtMs = now
        current.remaining -= 1
        if (current.remaining <= 0) active = null
    }

    /** gkrost/unidrive-cli#1330: the sealed sweep [sweepId] was dropped; its bar goes, the bar of any other sweep stays. */
    @Synchronized
    fun dropped(sweepId: String) {
        if (active?.sweepId == sweepId) active = null
    }

    /**
     * The sweep to report, or null when none is under way: nothing was declared, the last delete landed, or no marked
     * delete reached the engine for [SWEEP_QUIET_MS].
     */
    @Synchronized
    fun snapshot(): Snapshot? {
        val current = live(nowMs()) ?: return null
        return Snapshot(current.sweepId, current.total, current.remaining, current.startedAtMs)
    }

    /** [active] with the quiet expiry applied; a sweep the deletes stopped reaching is forgotten on the spot. */
    private fun live(now: Long): Sweep? {
        val current = active ?: return null
        if (now - current.lastActivityAtMs > SWEEP_QUIET_MS) {
            active = null
            return null
        }
        return current
    }

    companion object {
        /**
         * How long a sweep survives without a marked delete reaching the engine. The drain keeps landing ops within
         * seconds of each other; a single subtree rmdir of a large folder can occupy the engine for minutes before its
         * completion (gkrost/unidrive-cli#634 measured ~1.3 entries/s), so the window is generous, like the
         * [HydrationIpcHandler.OUTCOME_TTL_MS] the handle outcomes keep.
         */
        const val SWEEP_QUIET_MS: Long = 10 * 60_000L

        /**
         * The most items one sweep's mark can name. A hold of this many items would outlast any drain the client
         * drives; a mark past it, or a number too wide for the request parser's count window, reads as unmarked rather
         * than as a bar that can never drain.
         */
        const val SWEEP_TOTAL_MAX: Int = 10_000_000
    }
}
