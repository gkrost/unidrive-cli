package org.krost.unidrive.cli

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.krost.unidrive.engine.EnumerationEntryPoint
import org.krost.unidrive.http.UrlRedaction
import org.krost.unidrive.io.ndjsonLine
import org.krost.unidrive.ipc.IpcWire
import org.krost.unidrive.sync.EnumerateResult
import kotlin.coroutines.coroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * gkrost/unidrive-cli#1333: `enumerate.done` became the typed `EnumerateDoneEvent`. Its five variants must reach the wire byte for
 * byte as the handler built them by hand before: [handBuilt] is that code, kept here as the reference. The wire is what the
 * server writes, the emitted line after [ndjsonLine]. The message carries what an encoder can escape differently: quotes, a
 * backslash, a newline, a control character, a line separator, a non-ASCII letter and a slash.
 *
 * If this test is deleted or loosened, a field order, an omission or an escaping change of `enumerate.done` reaches clients unseen.
 */
class EnumerateDoneLinesTest {
    private val awkward = "a \"q\" \\ b\nc\u0001d e ü /f"

    // The handler's hand-built lines before #1333, verbatim.
    private fun handBuilt(
        jobId: String,
        variant: String,
        result: EnumerateResult = EnumerateResult(ok = true),
        message: String? = null,
    ): String =
        when (variant) {
            "busy" ->
                buildJsonObject {
                    put("event", "enumerate.done")
                    put("job_id", jobId)
                    put("ok", false)
                    put("error", "busy")
                    put("message", "another enumeration is running, so the reset was not applied; try again when it has finished")
                }.toString()
            "ok" ->
                buildJsonObject {
                    put("event", "enumerate.done")
                    put("job_id", jobId)
                    put("ok", true)
                    put("upserted", result.upserted)
                    put("reaped", result.reaped)
                    put("complete", result.complete)
                }.toString()
            "provider_error" ->
                buildJsonObject {
                    put("event", "enumerate.done")
                    put("job_id", jobId)
                    put("ok", false)
                    put("error", "provider_error")
                    put("message", UrlRedaction.redact(message ?: ""))
                }.toString()
            "shutdown" ->
                buildJsonObject {
                    put("event", "enumerate.done")
                    put("job_id", jobId)
                    put("ok", false)
                    put("error", "shutdown")
                }.toString()
            else -> error(variant)
        }

    private class Fake(
        val answer: suspend (Boolean) -> EnumerateResult,
    ) : EnumerationEntryPoint {
        override suspend fun enumerateRemoteIntoState(reset: Boolean): EnumerateResult = answer(reset)
    }

    private fun jobIdOf(reply: String): String = IpcWire.json.parseToJsonElement(reply).jsonObject.getValue("job_id").jsonPrimitive.content

    // The wire line of the one event a request emits, and the job id its reply named.
    private suspend fun emittedFor(
        engine: EnumerationEntryPoint,
        request: String = """{"verb":"sync.enumerate"}""",
    ): Pair<String, String> {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val emitted = mutableListOf<String>()
        val handler = EnumerateRpcHandler(engine, scope, emit = { emitted.add(it) })
        val jobId = jobIdOf(handler.handle("c", request))
        handler.awaitInFlight()
        scope.cancel()
        return jobId to ndjsonLine(emitted.single())
    }

    @Test
    fun the_five_enumerate_done_variants_reach_the_wire_byte_for_byte_as_they_were_built_by_hand() =
        runBlocking {
            for (result in listOf(EnumerateResult(ok = true, upserted = 3, reaped = 1, complete = true), EnumerateResult(ok = true))) {
                val (id, line) = emittedFor(Fake { result })
                assertEquals(ndjsonLine(handBuilt(id, "ok", result)), line, "success with $result")
            }

            val (busyId, busy) = emittedFor(Fake { EnumerateResult(ok = true, skipped = true) }, """{"verb":"sync.enumerate","reset":true}""")
            assertEquals(ndjsonLine(handBuilt(busyId, "busy")), busy, "a reset that met a running pass")

            for (text in listOf(awkward, null)) {
                val (id, line) = emittedFor(Fake { EnumerateResult(ok = false, error = text) })
                assertEquals(ndjsonLine(handBuilt(id, "provider_error", message = text)), line, "a failed result with message $text")
            }

            for (text in listOf(awkward, null)) {
                val (id, line) = emittedFor(Fake { throw java.io.IOException(text) })
                assertEquals(ndjsonLine(handBuilt(id, "provider_error", message = text)), line, "a thrown failure with message $text")
            }

            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val emitted = mutableListOf<String>()
            val entered = CompletableDeferred<Unit>()
            val handler = EnumerateRpcHandler(Fake { entered.complete(Unit); CompletableDeferred<EnumerateResult>().await() }, scope, emit = { emitted.add(it) })
            val id = jobIdOf(handler.handle("c", """{"verb":"sync.enumerate"}"""))
            withTimeout(5_000) { entered.await() }
            scope.cancel()
            withTimeout(5_000) { while (emitted.isEmpty()) kotlinx.coroutines.yield() }
            assertEquals(ndjsonLine(handBuilt(id, "shutdown")), ndjsonLine(emitted.single()), "the daemon closing mid-enumeration")
        }
}
