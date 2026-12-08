package org.krost.unidrive.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.krost.unidrive.sync.EnumerateResult
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EnumerateRpcHandlerTest {
    @Test
    fun enumerate_emits_terminal_done_event_with_counts(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true, upserted = 3, reaped = 1, complete = true))
        val emitted = mutableListOf<String>()
        val handler = EnumerateRpcHandler(engine, scope, emit = { emitted.add(it) })

        val reply = handler.handle("conn-1", """{"verb":"sync.enumerate","reset":false}""")
        assertTrue(reply.contains("\"ok\":true"), "sync reply must accept the request: $reply")
        handler.awaitInFlight()

        assertEquals(1, emitted.size)
        val ev = emitted.single()
        assertTrue(ev.contains("\"event\":\"enumerate.done\""), ev)
        assertTrue(ev.contains("\"ok\":true"), ev)
        assertTrue(ev.contains("\"upserted\":3"), ev)
        assertTrue(ev.contains("\"reaped\":1"), ev)
        assertTrue(ev.contains("\"complete\":true"), ev)
    }

    @Test
    fun enumerate_reports_provider_error_on_failed_result(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = false, error = "boom \"quoted\""))
        val emitted = mutableListOf<String>()
        val handler = EnumerateRpcHandler(engine, scope, emit = { emitted.add(it) })

        handler.handle("conn-1", """{"verb":"sync.enumerate","reset":false}""")
        handler.awaitInFlight()

        val ev = emitted.single()
        assertTrue(ev.contains("\"ok\":false"), ev)
        assertTrue(ev.contains("\"error\":\"provider_error\""), ev)
        // Encoder must escape the embedded quotes (raw string-concat would corrupt the JSON).
        assertTrue(ev.contains("""boom \"quoted\""""), ev)
    }

    // archive#1060: the message of a provider failure can quote a pre-authenticated URL.
    @Test
    fun enumerate_failure_messages_carry_no_url_query(): Unit = runBlocking {
        val text = "Request timeout has expired [url=https://x/y?tempauth=SECRET, request_timeout=600000 ms]"
        for (engine in listOf(
            RecordingEngine(enumerateResult = EnumerateResult(ok = false, error = text)),
            RecordingEngine(enumerateFailure = java.io.IOException(text)),
        )) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val emitted = mutableListOf<String>()
            val handler = EnumerateRpcHandler(engine, scope, emit = { emitted.add(it) })

            handler.handle("conn-1", """{"verb":"sync.enumerate","reset":false}""")
            handler.awaitInFlight()

            val ev = emitted.single()
            assertTrue("SECRET" !in ev, ev)
            assertTrue("[url=https://x/y?<redacted>, request_timeout=600000 ms]" in ev, ev)
        }
    }


    // archive#1037: see RefreshRoutingTest.refresh_reset_that_met_a_running_pass_is_not_reported_as_success.
    @Test
    fun enumerate_reset_that_met_a_running_pass_is_not_reported_as_success(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true, skipped = true))
        val emitted = mutableListOf<String>()
        val handler = EnumerateRpcHandler(engine, scope, emit = { emitted.add(it) })

        handler.handle("conn-1", """{"verb":"sync.enumerate","reset":true}""")
        handler.awaitInFlight()

        val ev = emitted.single()
        assertTrue(ev.contains("\"event\":\"enumerate.done\""), ev)
        assertTrue(ev.contains("\"ok\":false"), "a reset that did not run must not be reported as done: $ev")
        assertTrue(ev.contains("\"error\":\"busy\""), ev)
    }

    @Test
    fun enumerate_without_reset_that_met_a_running_pass_is_still_success(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true, skipped = true))
        val emitted = mutableListOf<String>()
        val handler = EnumerateRpcHandler(engine, scope, emit = { emitted.add(it) })

        handler.handle("conn-1", """{"verb":"sync.enumerate"}""")
        handler.awaitInFlight()

        assertTrue(emitted.single().contains("\"ok\":true"), emitted.single())
    }

    // The flag is read like refresh.run reads its own: a top-level boolean only. A `reset` nested in another field
    // used to start a full relist of the drive.
    @Test
    fun enumerate_reads_reset_only_from_the_top_level_of_the_request(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        handler.handle("conn-1", """{"verb":"sync.enumerate","note":{"reset":true},"list":[{"reset":true}]}""")
        handler.awaitInFlight()

        assertEquals(false, engine.lastReset, "a nested reset is no reset")
    }

    // gkrost/unidrive-cli#1348: as refresh.run (gkrost/unidrive-cli#1334), a top-level `reset` that is not a JSON
    // boolean is refused invalid_reset before anything runs; a quoted word used to read as no reset.
    @Test
    fun enumerate_refuses_a_quoted_true_reset_as_invalid_reset(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        for (value in listOf("\"true\"", "\"false\"")) {
            assertEquals(
                """{"ok":false,"error":"invalid_reset"}""",
                handler.handle("conn-1", """{"verb":"sync.enumerate","reset":$value}"""),
                "reset=$value",
            )
            assertEquals(0, engine.enumerateCount.get(), "reset=$value: the refusal starts no enumeration")
        }
    }

    @Test
    fun enumerate_refuses_a_yes_reset_as_invalid_reset(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        assertEquals("""{"ok":false,"error":"invalid_reset"}""", handler.handle("conn-1", """{"verb":"sync.enumerate","reset":"yes"}"""))
        assertEquals(0, engine.enumerateCount.get(), "the refusal starts no enumeration")
    }

    @Test
    fun enumerate_refuses_a_numeric_reset_as_invalid_reset(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        for (value in listOf("1", "0")) {
            assertEquals(
                """{"ok":false,"error":"invalid_reset"}""",
                handler.handle("conn-1", """{"verb":"sync.enumerate","reset":$value}"""),
                "reset=$value",
            )
            assertEquals(0, engine.enumerateCount.get(), "reset=$value: the refusal starts no enumeration")
        }
    }

    @Test
    fun enumerate_refuses_a_null_reset_as_invalid_reset(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        assertEquals("""{"ok":false,"error":"invalid_reset"}""", handler.handle("conn-1", """{"verb":"sync.enumerate","reset":null}"""))
        assertEquals(0, engine.enumerateCount.get(), "the refusal starts no enumeration")
    }

    @Test
    fun enumerate_refuses_an_array_or_object_reset_as_invalid_reset(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        for (value in listOf("[true]", """{"value":true}""")) {
            assertEquals(
                """{"ok":false,"error":"invalid_reset"}""",
                handler.handle("conn-1", """{"verb":"sync.enumerate","reset":$value}"""),
                "reset=$value",
            )
            assertEquals(0, engine.enumerateCount.get(), "reset=$value: the refusal starts no enumeration")
        }
    }

    @Test
    fun an_absent_reset_is_a_plain_enumerate_not_a_refusal(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        val reply = handler.handle("conn-1", """{"verb":"sync.enumerate"}""")
        assertTrue(reply.startsWith("""{"ok":true"""), "an absent flag is no refusal: $reply")
        handler.awaitInFlight()
        assertEquals(1, engine.enumerateCount.get(), "the plain run started")
        assertEquals(false, engine.lastReset, "an absent flag is no reset")
    }

    @Test
    fun a_refused_enumerate_holds_no_in_flight_slot_and_emits_no_done(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val emitted = mutableListOf<String>()
        val handler = EnumerateRpcHandler(engine, scope, emit = { emitted.add(it) })

        assertEquals("""{"ok":false,"error":"invalid_reset"}""", handler.handle("conn-1", """{"verb":"sync.enumerate","reset":"true"}"""))
        assertEquals(null, handler.inFlightJobId(), "the refusal reserved nothing")
        assertEquals(emptyList(), emitted, "the refusal emits no enumerate.done")

        val next = handler.handle("conn-1", """{"verb":"sync.enumerate","reset":true}""")
        assertTrue(next.startsWith("""{"ok":true"""), "the next valid request is not answered busy: $next")
        handler.awaitInFlight()
        assertEquals(true, engine.lastReset, "the valid reset ran")
    }

    // The refusal is a property of the request, not of the daemon's state: like refresh.run, it is answered
    // invalid_reset even while another enumeration holds the slot (not busy).
    @Test
    fun a_non_boolean_reset_is_refused_even_while_an_enumeration_is_in_flight(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true), gate = gate)
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        handler.handle("conn-1", """{"verb":"sync.enumerate","reset":true}""")
        repeat(200) {
            if (engine.enumerateCalled) return@repeat
            kotlinx.coroutines.yield()
        }
        assertTrue(engine.enumerateCalled, "the first enumeration must be in flight before the refusal")
        val firstJobId = handler.inFlightJobId()

        assertEquals(
            """{"ok":false,"error":"invalid_reset"}""",
            handler.handle("conn-2", """{"verb":"sync.enumerate","reset":"yes"}"""),
            "the refusal is answered, not busy",
        )
        assertEquals(firstJobId, handler.inFlightJobId(), "the refusal left the running enumeration's slot alone")
        gate.complete(Unit)
        handler.awaitInFlight()
        assertEquals(1, engine.enumerateCount.get(), "the refusal started no second enumeration")
    }

    // The order is refresh.run's: invalid flag, then paused, then busy. A paused daemon still says the request was
    // malformed, so a client fixes it instead of waiting for a resume that would only bring the refusal.
    @Test
    fun a_non_boolean_reset_is_refused_invalid_reset_even_while_paused(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        val handler = EnumerateRpcHandler(engine, scope, emit = {}, paused = { true })

        assertEquals("""{"ok":false,"error":"invalid_reset"}""", handler.handle("conn-1", """{"verb":"sync.enumerate","reset":"true"}"""))
        assertEquals("""{"ok":false,"error":"paused"}""", handler.handle("conn-1", """{"verb":"sync.enumerate","reset":true}"""), "a valid request is still paused")
        assertEquals(0, engine.enumerateCount.get(), "nothing started")
    }

    @Test
    fun second_concurrent_enumerate_returns_busy(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true), gate = gate)
        val handler = EnumerateRpcHandler(engine, scope, emit = {})

        val first = handler.handle("conn-1", """{"verb":"sync.enumerate","reset":true}""")
        assertTrue(first.contains("\"ok\":true"), first)

        // Yield until the launched job has actually entered enumerate (gated open).
        repeat(200) {
            if (engine.enumerateCalled) return@repeat
            kotlinx.coroutines.yield()
        }
        assertTrue(engine.enumerateCalled, "first enumerate must be in flight before the busy check")
        val second = handler.handle("conn-2", """{"verb":"sync.enumerate"}""")
        assertTrue(second.contains("\"ok\":false"), second)
        assertTrue(second.contains("\"error\":\"busy\""), second)

        gate.complete(Unit)
        handler.awaitInFlight()
        assertEquals(true, engine.lastReset)
        assertNotNull(handler)
    }

    @Test
    fun enumerate_emits_shutdown_on_daemon_close_and_ends_cancelled(): Unit = runBlocking {
        // Cancelling the daemon scope while an enumeration is in flight must emit
        // the shutdown terminal event (the view consumer needs closure), release
        // the in-flight slot, and NOT swallow the CancellationException into a
        // normal completion.
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val gate = CompletableDeferred<Unit>()
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true), gate = gate)
        val emitted = mutableListOf<String>()
        val handler = EnumerateRpcHandler(engine, scope, emit = { emitted.add(it) })

        handler.handle("conn-1", """{"verb":"sync.enumerate"}""")

        // Wait until the enumeration has actually suspended inside the engine.
        repeat(200) {
            if (engine.enumerateCalled) return@repeat
            kotlinx.coroutines.yield()
        }
        assertTrue(engine.enumerateCalled, "enumerate must be in flight before the close")

        // Simulate daemon close while the enumeration is suspended; the gate is
        // never completed, so the coroutine resumes with CancellationException.
        scope.cancel()
        repeat(200) {
            if (emitted.isNotEmpty()) return@repeat
            kotlinx.coroutines.yield()
        }

        val ev = emitted.single()
        assertTrue(ev.contains("\"event\":\"enumerate.done\""), ev)
        assertTrue(ev.contains("\"ok\":false"), ev)
        assertTrue(ev.contains("\"error\":\"shutdown\""), "scope cancellation must emit shutdown, not provider_error: $ev")
        assertEquals(null, handler.inFlightJobId(), "the in-flight slot must be released on shutdown")
    }

    // archive#778: no cloud enumeration while the daemon is paused: the verb is refused, the poll's guarded run skips.
    @Test
    fun enumerate_is_refused_while_paused_and_runs_again_after_resume(): Unit = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = RecordingEngine(enumerateResult = EnumerateResult(ok = true))
        var paused = true
        val handler = EnumerateRpcHandler(engine, scope, emit = {}, paused = { paused })

        assertEquals("""{"ok":false,"error":"paused"}""", handler.handle("conn-1", """{"verb":"sync.enumerate"}"""))
        assertEquals(null, handler.runGuarded(reset = false), "the poll's run is skipped while paused")
        assertEquals(0, engine.enumerateCount.get(), "no cloud enumeration starts while paused")
        assertTrue(!handler.isInFlight(), "a refusal leaves the in-flight guard free")

        paused = false
        assertTrue(handler.handle("conn-1", """{"verb":"sync.enumerate"}""").contains("\"ok\":true"))
        handler.awaitInFlight()
        assertTrue(handler.runGuarded(reset = false)?.ok == true)
        assertEquals(2, engine.enumerateCount.get())
    }
}
