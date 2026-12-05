package org.krost.unidrive.http

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Two-lane request priority for [HttpRetryBudget], installed with `withContext(Priority.Foreground) { ... }`
 * and read in the provider's HTTP wrapper through [currentPriority].
 *
 * The default is [Background]: work the engine does on its own timetable. [Foreground] means a transfer for
 * this exact item is under way and the user is waiting for bytes.
 *
 * The element propagates through `async`/`launch` but NOT across `runBlocking`; the one such site in scope,
 * `InternxtProvider.maxFileSizeBytes()`, is a one-shot at startup and stays Background.
 *
 * [Promotable] lets [InFlightDedup] share a mutable priority between a winner and later joiners: when a
 * [Foreground] caller joins a [Background] in-flight key, the shared reference flips and the winner's loop in
 * [HttpRetryBudget.awaitSlot] sees it on its next iteration.
 */
sealed class Priority : AbstractCoroutineContextElement(Key) {
    /** The effective lane: [Foreground] and [Background] return themselves, [Promotable] dereferences its holder. */
    abstract fun resolve(): Priority

    object Foreground : Priority() {
        override fun resolve(): Priority = this
    }

    object Background : Priority() {
        override fun resolve(): Priority = this
    }

    /** Priority backed by a shared [AtomicReference] so [InFlightDedup], the only constructor, can promote it mid-flight. */
    class Promotable(val ref: AtomicReference<Priority>) : Priority() {
        override fun resolve(): Priority = ref.get().resolve()

        // Completed by [InFlightDedup] on promotion, so a [HttpRetryBudget.withPermit] waiter parked on the
        // background share re-runs admission at once: a reserved user slot may be free.
        internal val promoted = CompletableDeferred<Unit>()
    }

    companion object Key : CoroutineContext.Key<Priority>
}

/** The effective request priority of the coroutine context; [Priority.Background] when none is installed. */
suspend fun currentPriority(): Priority =
    (coroutineContext[Priority] ?: Priority.Background).resolve()
