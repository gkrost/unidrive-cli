package org.krost.unidrive.http

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Folds concurrent loads for the same key into one: the first caller's loader runs, later callers await the
 * same `Deferred<V>`. Not a cache: the entry is removed when the load completes, success or failure (no
 * negative caching), so the next call runs the loader again.
 *
 * - The shared deferred is `LAZY` and a child of the winner's `coroutineScope`; cancelling the winner cancels
 *   the load. A joiner that is still active then takes the key again and runs or joins a fresh load.
 *   Cancelling a joiner never touches the load.
 * - A joiner waits at most [joinPatienceMs] and then fails with a [SocketTimeoutException]; the shared load
 *   keeps running for its other waiters. The winner's own wait is bounded by its loader's timeouts instead.
 * - Keys must be stable and collision-free, e.g. `"<provider>:<operation>:<argument>"`; two different
 *   operations sharing a key would swap return values.
 * - `K : Any` because `ConcurrentHashMap` rejects null keys.
 *
 * ```
 * private val folderContentsDedup = InFlightDedup<String, FolderContentResponse>()
 *
 * suspend fun getFolderContents(uuid: String): FolderContentResponse =
 *     folderContentsDedup.load(uuid) { fetchFolderContentsFromServer(uuid) }
 * ```
 */
class InFlightDedup<K : Any, V>(
    private val joinPatienceMs: Long = DEFAULT_JOIN_PATIENCE_MS,
) {
    companion object {
        /** Generous on purpose: a winner's paged listing may legitimately run long; this only frees joiners from a hang. */
        const val DEFAULT_JOIN_PATIENCE_MS: Long = 300_000L
    }

    private object SharedLoadCancelled

    private data class Entry<V>(
        val deferred: Deferred<V>,
        val priority: Priority.Promotable,
    )

    private val inFlight = ConcurrentHashMap<K, Entry<V>>()

    /** Runs [loader] under [key], deduplicated against any outstanding call for the same key. */
    suspend fun load(
        key: K,
        loader: suspend () -> V,
    ): V = load(key, Priority.Background, loader)

    /**
     * Priority-aware variant of [load]. A later caller with a higher priority promotes the in-flight entry
     * (only Background to Foreground, never back); the winner's loader sees it on the next yield of
     * [HttpRetryBudget.awaitSlot] through the [Priority.Promotable] element on its scope.
     */
    suspend fun load(
        key: K,
        priority: Priority,
        loader: suspend () -> V,
    ): V {
        while (true) {
            val result = loadOnce(key, priority, loader)
            if (result !== SharedLoadCancelled) {
                @Suppress("UNCHECKED_CAST")
                return result as V
            }
        }
    }

    // One attempt. Returns [SharedLoadCancelled] when this caller joined another caller's load and that caller was
    // cancelled while the load ran: the joiner's own job is still active then, so it takes the key again instead of
    // failing with somebody else's cancellation.
    private suspend fun loadOnce(
        key: K,
        priority: Priority,
        loader: suspend () -> V,
    ): Any? =
        coroutineScope {
            inFlight[key]?.let { entry ->
                promote(entry.priority, priority)
                return@coroutineScope join(key, entry)
            }

            // LAZY, so the loser does not leak a started coroutine. The Promotable priority on the loader's context
            // makes a later caller's promotion visible inside the loader.
            val sharedPriority = Priority.Promotable(AtomicReference(priority))
            val deferred =
                async(
                    context = sharedPriority,
                    start = CoroutineStart.LAZY,
                ) {
                    loader()
                }
            val entry = Entry(deferred, sharedPriority)
            val winner = inFlight.putIfAbsent(key, entry) ?: entry
            if (winner !== entry) {
                // Lost the race. The deferred is a child of this coroutineScope, and the scope does not return
                // while a child is unfinished: an unstarted LAZY child never finishes, so it is cancelled.
                deferred.cancel()
                promote(winner.priority, priority)
                return@coroutineScope join(key, winner)
            }
            try {
                // Not bounded by the joiner's patience: a timeout here would fail this coroutineScope and so cancel
                // the shared load, failing every joiner that still waits for it.
                winner.deferred.await()
            } finally {
                // Conditional remove: a later load() for the same key may already have installed a new entry.
                inFlight.remove(key, winner)
            }
        }

    // Awaits the load another caller started, for at most [joinPatienceMs]. The load is a child of the starter's
    // scope, so the starter's cancellation reaches it with a CancellationException that is not ours. On timeout the
    // entry stays (the winner's finally removes it) and the deferred is not cancelled; a [SocketTimeoutException]
    // is a real failure that callers already handle, unlike a cancellation or a null for a nullable [V].
    private suspend fun join(
        key: K,
        entry: Entry<V>,
    ): Any? =
        try {
            withTimeout(joinPatienceMs) { entry.deferred.await() }
        } catch (_: TimeoutCancellationException) {
            // withTimeout's own timeout leaves this coroutine active; an outer cancellation does not.
            currentCoroutineContext().ensureActive()
            throw SocketTimeoutException(
                "the in-flight load this caller joined did not complete in $joinPatienceMs ms; " +
                    "the joiner gave up, the shared load keeps running (gkrost/unidrive-cli#74)",
            )
        } catch (_: CancellationException) {
            // Our own cancellation propagates; the starter's does not.
            currentCoroutineContext().ensureActive()
            inFlight.remove(key, entry)
            SharedLoadCancelled
        }

    /** Number of outstanding keys, for tests. */
    internal fun inFlightCount(): Int = inFlight.size

    private fun promote(
        lane: Priority.Promotable,
        candidate: Priority,
    ) {
        // Monotonic: a Background candidate never demotes a Foreground entry.
        if (candidate.resolve() != Priority.Foreground) return
        while (true) {
            val cur = lane.ref.get()
            if (cur.resolve() == Priority.Foreground) break
            if (lane.ref.compareAndSet(cur, Priority.Foreground)) break
        }
        lane.promoted.complete(Unit)
    }
}
