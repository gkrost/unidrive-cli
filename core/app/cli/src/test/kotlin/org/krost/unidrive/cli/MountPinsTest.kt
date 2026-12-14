package org.krost.unidrive.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.hydration.HydrateResult
import org.krost.unidrive.hydration.HydrationError
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.time.Instant
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/universal-drive-core#1450 B2, the daemon side of `pin` on a mount profile: a stored rule, applied eagerly. The
 * rows are a real state database; the download is a recording fake of `hydration.hydrate`.
 */
class MountPinsTest {
    private class Setup(val db: StateDatabase, val pins: MountPins, val hydrated: MutableList<String>, val scope: CoroutineScope) {
        fun pinned(path: String): Boolean = db.getEntry(path)?.isPinned == true

        /** Waits for the downloads the pins started. */
        suspend fun settle() {
            scope.coroutineContext.job.children.toList().forEach { it.join() }
        }
    }

    private fun withPins(
        budget: Long = 0,
        failing: Set<String> = emptySet(),
        body: suspend (Setup) -> Unit,
    ) = runBlocking {
        val dir = TestScratch.directory("mount-pins")
        val db = StateDatabase(dir.resolve("state.db")).also { it.initialize() }
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
        val hydrated = Collections.synchronizedList(mutableListOf<String>())
        val hydrate: suspend (String) -> HydrateResult = { path ->
            hydrated += path
            if (path in failing) HydrateResult.Failed(HydrationError.Generic("provider down")) else HydrateResult.Ok
        }
        try {
            for (path in listOf("/x/a.bin", "/x/b.bin", "/y/c.bin")) db.upsertEntry(row(path))
            db.upsertEntry(row("/x", folder = true))
            body(Setup(db, MountPins(db, hydrate, budget, scope), hydrated, scope))
        } finally {
            scope.coroutineContext.job.cancel()
            db.close()
            dir.toFile().deleteRecursively()
        }
    }

    private fun row(
        path: String,
        folder: Boolean = false,
        size: Long = 800,
    ) = SyncEntry(
        path = path,
        remoteId = "id$path",
        remoteHash = null,
        remoteSize = if (folder) 0 else size,
        remoteModified = Instant.parse("2026-12-01T00:00:00Z"),
        localMtime = null,
        localSize = null,
        isFolder = folder,
        isPinned = false,
        isHydrated = false,
        lastSynced = Instant.parse("2026-12-01T00:00:00Z"),
    )

    private fun req(
        verb: String,
        pattern: String?,
    ) = if (pattern == null) """{"verb":"$verb"}""" else """{"verb":"$verb","pattern":"$pattern"}"""

    private fun String.json(): JsonObject = Json.parseToJsonElement(this).jsonObject

    @Test
    fun `pin through the daemon sets is_pinned on every matching row`() =
        withPins { s ->
            val reply = s.pins.pin(req(MountPins.PIN, "x/*")).json()
            assertEquals("true", reply["ok"]?.jsonPrimitive?.content, reply.toString())
            assertEquals(2, reply["pinned"]?.jsonPrimitive?.content?.toInt())
            assertTrue(s.pinned("/x/a.bin") && s.pinned("/x/b.bin"))
            assertFalse(s.pinned("/y/c.bin"), "a row the rule does not match")
            assertFalse(s.pinned("/x"), "a folder is never pinned")
            assertEquals(listOf("x/*" to true), s.db.getPinRules(), "the rule is stored")
        }

    @Test
    fun `a pin downloads the matching rows at once`() =
        withPins { s ->
            s.pins.pin(req(MountPins.PIN, "x/*"))
            s.settle()
            assertEquals(listOf("/x/a.bin", "/x/b.bin"), s.hydrated.sorted())
        }

    @Test
    fun `unpin clears is_pinned on the rows the rule pinned`() =
        withPins { s ->
            s.pins.pin(req(MountPins.PIN, "x/*"))
            val reply = s.pins.unpin(req(MountPins.UNPIN, "x/*")).json()
            assertEquals(2, reply["unpinned"]?.jsonPrimitive?.content?.toInt(), reply.toString())
            assertFalse(s.pinned("/x/a.bin") || s.pinned("/x/b.bin"))
            assertTrue(s.db.getPinRules().isEmpty())
        }

    @Test
    fun `unpin keeps is_pinned on a row another rule still matches`() =
        withPins { s ->
            s.pins.pin(req(MountPins.PIN, "x/*"))
            s.pins.pin(req(MountPins.PIN, "**/a.bin"))
            s.pins.unpin(req(MountPins.UNPIN, "x/*"))
            assertTrue(s.pinned("/x/a.bin"), "still pinned by **/a.bin")
            assertFalse(s.pinned("/x/b.bin"))
        }

    @Test
    fun `a row that arrives after the pin is pinned and downloaded`() =
        withPins { s ->
            s.pins.pin(req(MountPins.PIN, "x/*"))
            s.settle()
            s.db.upsertEntry(row("/x/new.bin"))
            s.pins.onRowsChanged(listOf("/x/new.bin"), full = false)
            s.settle()
            assertTrue(s.pinned("/x/new.bin"))
            assertTrue("/x/new.bin" in s.hydrated, s.hydrated.toString())
        }

    @Test
    fun `a pin past the cache budget still pins and reports the budget and the overshoot`() =
        withPins(budget = 1000) { s ->
            val reply = s.pins.pin(req(MountPins.PIN, "x/*")).json()
            assertEquals("true", reply["ok"]?.jsonPrimitive?.content, reply.toString())
            assertTrue(s.pinned("/x/a.bin") && s.pinned("/x/b.bin"), "pinned anyway")
            assertEquals(1600L, reply["pinned_bytes"]?.jsonPrimitive?.content?.toLong())
            assertEquals(1000L, reply["budget_bytes"]?.jsonPrimitive?.content?.toLong())
            assertEquals(600L, reply["over_by_bytes"]?.jsonPrimitive?.content?.toLong())
        }

    @Test
    fun `a pin within the budget or with an unlimited cache reports no overshoot`() {
        for (budget in listOf(0L, 10_000L)) {
            withPins(budget = budget) { s ->
                val reply = s.pins.pin(req(MountPins.PIN, "x/*")).json()
                assertNull(reply["over_by_bytes"], "budget $budget: $reply")
            }
        }
    }

    @Test
    fun `the stored rules are applied at start and the newly pinned files are returned for download`() =
        withPins { s ->
            // A rule an earlier pin left, as on a long-standing mount profile.
            s.db.addPinRule("y/*", pinned = true)
            assertEquals(listOf("/y/c.bin"), s.pins.applyAtStart())
            assertTrue(s.pinned("/y/c.bin"))
            assertTrue(s.hydrated.isEmpty(), "nothing is downloaded before the sweep")
        }

    @Test
    fun `the daemon logs its stored pin rules at start before it applies them`() =
        withPins { s ->
            s.db.addPinRule("y/*", pinned = true)
            val logger = org.slf4j.LoggerFactory.getLogger(MountPins::class.java) as ch.qos.logback.classic.Logger
            val appender = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                s.pins.applyAtStart()
            } finally {
                logger.detachAppender(appender)
            }
            assertTrue(appender.list.any { "pin rules stored for this profile: y/*" in it.formattedMessage }, appender.list.map { it.formattedMessage }.toString())
        }

    @Test
    fun `a daemon start applies the stored rules before the cache sweep and downloads after it`() =
        withPins { s ->
            s.db.addPinRule("y/*", pinned = true)
            var pinnedAtSweep = false
            var downloadsAtSweep = -1
            launchCacheStart(s.scope, kotlinx.coroutines.Dispatchers.IO, {
                pinnedAtSweep = s.pinned("/y/c.bin")
                downloadsAtSweep = s.hydrated.size
            }, s.pins).join()
            s.settle()
            assertTrue(pinnedAtSweep, "the sweep sees the row pinned, so it keeps the copy")
            assertEquals(0, downloadsAtSweep, "nothing is downloaded before the sweep")
            assertEquals(listOf("/y/c.bin"), s.hydrated)
        }

    // ── error paths ──────────────────────────────────────────────────────────────────

    @Test
    fun `pin without a pattern or with an empty one is refused and stores nothing`() =
        withPins { s ->
            assertEquals("missing_pattern", s.pins.pin(req(MountPins.PIN, null)).json()["error"]?.jsonPrimitive?.content)
            assertEquals("invalid_pattern", s.pins.pin(req(MountPins.PIN, "")).json()["error"]?.jsonPrimitive?.content)
            assertTrue(s.db.getPinRules().isEmpty())
        }

    @Test
    fun `unpin of a rule that is not stored is refused and changes nothing`() =
        withPins { s ->
            s.pins.pin(req(MountPins.PIN, "x/*"))
            assertEquals("no_such_rule", s.pins.unpin(req(MountPins.UNPIN, "y/*")).json()["error"]?.jsonPrimitive?.content)
            assertTrue(s.pinned("/x/a.bin"))
            assertEquals(listOf("x/*" to true), s.db.getPinRules())
        }

    @Test
    fun `a pinned file whose download fails stays pinned and the others are downloaded`() =
        withPins(failing = setOf("/x/a.bin")) { s ->
            s.pins.pin(req(MountPins.PIN, "x/*"))
            s.settle()
            assertTrue(s.pinned("/x/a.bin"), "kept for the next start")
            assertTrue("/x/b.bin" in s.hydrated)
            assertTrue("/x/a.bin" in s.pins.applyAtStart(), "the next start downloads it again")
        }
}
