package org.krost.unidrive.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.krost.unidrive.http.RequestStatusSnapshot

/**
 * `requests` of `daemon.status` (gkrost/unidrive-cli#74), in a file of its own beside StatusHealthJson (whose
 * function-count detekt baseline it would otherwise grow): the provider's own account of its HTTP calls, so a
 * stalled transfer can be diagnosed without reading the log — per endpoint class how many calls are in flight and
 * how old the oldest is, per throttle budget the free slots and the ones reserved for user ops, then (gkrost/unidrive-cli#460) the attempts per class
 * since the daemon started. Null for a provider whose HTTP layer cannot account for its calls: absent from the
 * reply then, like quota.
 */
internal fun requestStatusJson(status: RequestStatusSnapshot?): JsonObject? =
    status?.let {
        buildJsonObject {
            putJsonArray("in_flight") {
                for (open in it.inFlight) {
                    add(
                        buildJsonObject {
                            put("class", open.endpointClass)
                            put("count", open.count)
                            put("oldest_ms", open.oldestMs)
                        },
                    )
                }
            }
            put("free_slots", buildJsonObject { it.freeSlots.entries.sortedBy { slot -> slot.key }.forEach { (k, v) -> put(k, v) } })
            put("reserved_slots", buildJsonObject { it.reservedSlots.entries.sortedBy { slot -> slot.key }.forEach { (k, v) -> put(k, v) } })
            put("total", buildJsonObject { it.totals.forEach { (k, v) -> put(k, v) } })
        }
    }
