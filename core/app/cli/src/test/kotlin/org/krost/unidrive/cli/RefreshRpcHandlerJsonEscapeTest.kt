package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.ipc.RefreshDoneEvent
import kotlin.test.Test
import kotlin.test.assertEquals

/** A `refresh.done` message with backslashes, quotes, line breaks or control chars is valid JSON and reads back unchanged. */
class RefreshRpcHandlerJsonEscapeTest {
    private fun line(message: String?): String =
        RefreshDoneEvent(jobId = "j1", ok = false, error = "provider_error", message = message ?: "").encode()

    // Writes message into the event as the handler does and parses the line back.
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
