package org.krost.unidrive.http

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The requests of one HTTP client that are open now, per endpoint class: what daemon.status's `requests` object
 * reports. The [RequestId] plugin opens an entry when an attempt is handed to the engine and closes it when the
 * attempt ends, however it ends; a request whose answer never comes stays open, which is how a stalled transfer
 * is diagnosed. Entries hold times, never ids or paths (see [EndpointClassifier]).
 *
 * Ages are monotonic elapsed time, not wall time: a host clock correction must not make a long request look
 * new. [nowNanos] is the test seam. Read from any thread while requests run.
 */
class RequestInFlight(
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val started = ConcurrentHashMap<String, ConcurrentLinkedQueue<Long>>()

    // Every attempt ever opened, per class (a retry is an attempt of its own).
    private val opened = ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder>()

    /** Opens one in-flight entry for [endpointClass]; the returned handle closes it. */
    fun started(endpointClass: String): AutoCloseable {
        val atNanos = nowNanos()
        opened.computeIfAbsent(endpointClass) { java.util.concurrent.atomic.LongAdder() }.increment()
        started.computeIfAbsent(endpointClass) { ConcurrentLinkedQueue() }.add(atNanos)
        return AutoCloseable { started[endpointClass]?.remove(atNanos) }
    }

    /**
     * The classes with entries open now, sorted by class: how many are open and how long the oldest has been.
     * Empty when the client has nothing open.
     */
    fun snapshot(): List<InFlightRequests> =
        nowNanos().let { now ->
            started.entries.mapNotNull { (clazz, times) ->
                // nanoTime values are only comparable by difference (they may wrap)
                val oldestAgeNanos = times.maxOfOrNull { now - it } ?: return@mapNotNull null
                InFlightRequests(clazz, times.size, (oldestAgeNanos / 1_000_000L).coerceAtLeast(0))
            }.sortedBy { it.endpointClass }
        }

    /** Attempts each endpoint class has opened since this client was made, sorted by class: a retry counts again, an open attempt already counts. */
    fun totals(): Map<String, Long> = opened.entries.associateTo(sortedMapOf()) { it.key to it.value.sum() }
}

/** The requests of one endpoint class that are open now, and how long the oldest of them has been in flight. */
data class InFlightRequests(
    val endpointClass: String,
    val count: Int,
    val oldestMs: Long,
)

/**
 * What a provider's HTTP layer answers about its requests now: per-class in-flight entries of its clients and
 * the free slots of its throttle budgets (daemon.status's `requests`). Budget names are the provider service's
 * own; a class names an endpoint, never a path or an id.
 */
data class RequestStatusSnapshot(
    val inFlight: List<InFlightRequests>,
    val freeSlots: Map<String, Int>,
    /** Attempts per endpoint class since the client was made ([RequestInFlight.totals]). */
    val totals: Map<String, Long> = emptyMap(),
    /** Per budget, the slots only a user-driven caller may take now ([HttpRetryBudget.reservedSlots]). */
    val reservedSlots: Map<String, Int> = emptyMap(),
)
