package org.krost.unidrive.cli

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.krost.unidrive.hydration.HydrationImpl
import org.krost.unidrive.sync.HydrationStatsSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * gkrost/unidrive-cli#606: the `stats` member of `daemon.status`'s `cache` object — the hydration_stats satellite
 * table's aggregate, present once the table has rows (the idle corpus reply pins the absent shape, and the
 * capability pins what a serving daemon lists).
 */
class CacheStatsStatusTest {
    @Test
    fun `the cache member carries the stats aggregate once the table has rows`() {
        val json = HydrationImpl.CacheHealth(10L, 20L, HydrationStatsSummary(paths = 3, placements = 7, firstAtMs = 1_000, lastAccessAtMs = 2_000)).toJson()

        val stats = requireNotNull(json["stats"]).jsonObject
        assertEquals(3, stats["paths"]!!.jsonPrimitive.int)
        assertEquals(7L, stats["placements"]!!.jsonPrimitive.long)
        assertEquals(1_000L, stats["first_at_ms"]!!.jsonPrimitive.long)
        assertEquals(2_000L, stats["last_access_at_ms"]!!.jsonPrimitive.long)
        // The members the cache object carried before the table existed stay where they were.
        assertEquals(10L, json["bytes"]!!.jsonPrimitive.long)
        assertEquals(20L, json["budget_bytes"]!!.jsonPrimitive.long)
    }

    @Test
    fun `the cache member carries no stats member while the table has no rows`() {
        val empty = HydrationImpl.CacheHealth(10L, 20L, HydrationStatsSummary(0, 0, 0, 0)).toJson()
        assertFalse("stats" in empty.keys, "an empty table reports no member: present only while there is something to report")

        val before = HydrationImpl.CacheHealth(10L, 20L).toJson()
        assertFalse("stats" in before.keys, "the pre-#606 shape is unchanged where no stats layer runs")
    }
}
