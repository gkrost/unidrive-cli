package org.krost.unidrive.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * gkrost/unidrive-cli#1119: the read scope's provider budget. Three READ verbs make the daemon call the provider with
 * the profile's credentials on a client's say-so: `hydration.locate` (every id of a request is a provider call, up to
 * 5,000 of them), `hydration.open_read` (a download into the cache) and `scope.get {list_excluded:true}` — the last
 * already bounded by its handler to one root listing per 10 s, and never counted here. A read-scope connection past
 * its budget is refused `rate_limited` with the `retry_after_ms` it should wait; a full-scope connection (the mount,
 * `daemon stop`) is never counted. The windows are per connection: one client over its budget cannot spend another
 * connection's, as with the slots of [IpcClientSlots].
 *
 * The numbers are decision D2 of docs/dev/specs/security-workflow-plan.md as the plan words it, and wait for the
 * owner's recorded decision: about 600 `locate` ids and 30 `open_read` a minute, beside the 10 s of `scope.get`.
 * Pure functions over an injected clock, so the windows are testable without a socket.
 */
internal object IpcReadBudget {
    /** `locate` ids one connection's window may spend; one id is one provider call. */
    const val LOCATE_IDS_PER_MINUTE = 600

    /** `open_read` downloads one connection's window may spend. */
    const val OPEN_READ_PER_MINUTE = 30

    /** The spend window; a counter older than this restarts empty. */
    const val WINDOW_MS = 60_000L
    private const val WINDOW_NANOS = WINDOW_MS * 1_000_000L

    private const val LOCATE = "hydration.locate"
    private const val OPEN_READ = "hydration.open_read"

    /** One counter: when its window opened (nanos of the injected clock) and what the window has spent. */
    data class Window(val startNanos: Long, val spent: Int)

    /**
     * Null while a request of [cost] fits [limit] beside what [window] has spent at [nowNanos]; otherwise the
     * milliseconds (at least 1) until it fits again. A request whose cost alone exceeds [limit] never fits and waits a
     * whole window ([WINDOW_MS], the same line a fresh window answers with, so a client can pin it); `cost <= 0` never
     * counts — a `locate` without ids reaches its own refusal, not the budget's.
     */
    fun over(
        window: Window?,
        limit: Int,
        cost: Int,
        nowNanos: Long,
    ): Long? {
        if (cost <= 0) return null
        val fresh = window == null || nowNanos - window.startNanos >= WINDOW_NANOS
        if (fresh) return if (cost > limit) WINDOW_MS else null
        if (window.spent + cost > limit) return (WINDOW_MS - (nowNanos - window.startNanos) / 1_000_000L).coerceAtLeast(1L)
        return null
    }

    /** [window] after spending [cost] at [nowNanos]: a window older than [WINDOW_MS] restarts, otherwise the spend adds. */
    fun spent(
        window: Window?,
        cost: Int,
        nowNanos: Long,
    ): Window =
        if (window == null || nowNanos - window.startNanos >= WINDOW_NANOS) Window(nowNanos, cost) else window.copy(spent = window.spent + cost)

    /** The number of ids the `hydration.locate` request [line] names; 0 when it carries no array (the handler refuses it instead). */
    fun locateIds(line: String): Int {
        val request = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return 0
        return (request["ids"] as? JsonArray)?.size ?: 0
    }

    /**
     * The windows of one connection. [IpcAuth.Session] holds one per connection, so the budget is per connection, not
     * per daemon; the session's reader thread is the only writer, as with the session itself.
     */
    class Connection(private val nanoTime: () -> Long) {
        private var locate: Window? = null
        private var openRead: Window? = null

        /**
         * Null while [verb] fits this connection's budget — the request is spent first — otherwise the milliseconds
         * until it fits again (`retry_after_ms`). Only the two provider-bound read verbs count, [LOCATE] with the ids
         * the [line] names and [OPEN_READ] one per request; every other verb is answered exactly as before the budget.
         */
        fun over(
            verb: String?,
            line: String,
        ): Long? {
            val now = nanoTime()
            return when (verb) {
                LOCATE -> {
                    val cost = locateIds(line)
                    if (cost <= 0) return null
                    val wait = over(locate, LOCATE_IDS_PER_MINUTE, cost, now)
                    if (wait == null) locate = spent(locate, cost, now)
                    wait
                }
                OPEN_READ -> {
                    val wait = over(openRead, OPEN_READ_PER_MINUTE, 1, now)
                    if (wait == null) openRead = spent(openRead, 1, now)
                    wait
                }
                else -> null
            }
        }
    }
}
