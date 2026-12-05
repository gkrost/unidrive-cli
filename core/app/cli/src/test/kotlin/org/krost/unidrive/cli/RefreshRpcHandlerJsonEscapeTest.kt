package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.ipc.RefreshDoneEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `RefreshRpcHandler` previously escaped only double-quotes
 * (`e.message?.replace("\"", "\\\"")`) before embedding an exception/provider
 * message into the hand-built `refresh.done` terminal event. JSON strings also
 * require escaping backslashes, control characters (`\n`, `\r`, `\t`, `\b`,
 * `\f`) and bytes below 0x20 — so a Windows path (backslashes) or a multi-line
 * error message produced INVALID JSON that a strict client could not parse.
 *
 * The event is now the typed `RefreshDoneEvent`, written by kotlinx.serialization and
 * the NDJSON line escaper. These tests pin the escaping contract on that seam and prove
 * the line carries the message as valid, round-trippable JSON.
 *
 * Invariants are split one-per-test (orthogonal decomposition): a regression in
 * the special-char path can't hide behind the clean-message path, and vice
 * versa.
 */
class RefreshRpcHandlerJsonEscapeTest {
    private fun line(message: String?): String =
        RefreshDoneEvent(jobId = "j1", ok = false, error = "provider_error", message = message ?: "").encode()

    /** Write [message] into the event as the handler does and parse the line back. */
    private fun roundTrippedMessage(message: String?): String {
        val parsed = Json.parseToJsonElement(line(message)) as JsonObject
        return parsed["message"]!!.jsonPrimitive.content
    }

    /**
     * INVARIANT: a message with a backslash, an embedded quote, a newline
     * and a control char round-trips through the event as valid JSON with the
     * EXACT original content. This is the case the quote-only escape broke.
     *
     * Regression mode if removed/loosened: an exotic provider/exception message
     * (Windows path, multi-line stack text) again produces invalid `refresh.done`
     * JSON that a strict daemon client cannot parse.
     */
    @Test
    fun `message with backslash quote newline and control char round-trips as valid JSON`() {
        val original = "path C:\\Users\\x with \"quotes\" and \nnewline and \u0001 control"
        assertEquals(
            original,
            roundTrippedMessage(original),
            "special-char message must survive embedding + parse intact",
        )
    }

    /**
     * INVARIANT: NEL, LINE SEPARATOR and PARAGRAPH SEPARATOR never leave the escaper raw (a line reader may end the NDJSON
     * line at them), and the message still reads back (gkrost/unidrive-cli#222 item 1).
     */
    @Test
    fun `a message with NEL and the line and paragraph separators stays one line and round-trips`() {
        val original = "first\u0085second third fourth"
        val msg = line(original)
        assertEquals("", msg.filter { it == '\u0085' || it == '\u2028' || it == '\u2029' }, "raw separators in $msg")
        assertEquals(original, roundTrippedMessage(original))
    }

    /**
     * INVARIANT: a plain message (no special chars) still round-trips
     * unchanged — the fix must not corrupt the common case.
     */
    @Test
    fun `a clean message round-trips unchanged`() {
        val original = "provider returned 503 Service Unavailable"
        assertEquals(original, roundTrippedMessage(original))
    }

    /**
     * INVARIANT: a null message degrades to the empty JSON string,
     * matching the prior `?: ""` behaviour — no NPE, still valid JSON.
     */
    @Test
    fun `a null message becomes an empty JSON string`() {
        assertEquals("", roundTrippedMessage(null))
        assertEquals("""{"event":"refresh.done","job_id":"j1","ok":false,"error":"provider_error","message":""}""", line(null))
    }
}
