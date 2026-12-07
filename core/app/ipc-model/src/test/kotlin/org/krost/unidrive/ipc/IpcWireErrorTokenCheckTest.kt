package org.krost.unidrive.ipc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1332: the registry check of the encode site ([IpcWire.encode]). With JVM assertions on, as in every
 * test task, an encoded line whose `error` is a string must carry a token of [IpcErrorTokens], whatever path the token took
 * to the reply. The check silently stops guarding anything if assertions are switched off for the tests, or if a reply
 * model encodes past [IpcWire.encode]; `the_check_is_on_in_this_test_jvm` and the tests below fail first.
 */
class IpcWireErrorTokenCheckTest {
    private fun registryWithout(token: String): (String) -> Boolean = { it != token && IpcErrorTokens.ofWireError(it) != null }

    @Test
    fun the_check_is_on_in_this_test_jvm() {
        assertTrue(IpcWire::class.java.desiredAssertionStatus(), "the test task runs with -ea, or the encode site checks nothing")
    }

    @Test
    fun an_unregistered_error_fails_the_encode() {
        val failure = assertFailsWith<AssertionError> { ErrorReply(error = "not_a_registry_token").encode() }
        assertTrue("not_a_registry_token" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun a_typed_reply_whose_token_is_a_default_fails_once_the_token_leaves_the_registry() {
        val line = TooManyPathsReply(max = 1000).encode()
        assertNull(IpcWire.unregisteredError(line), "too_many_paths is registered")
        assertEquals("too_many_paths", IpcWire.unregisteredError(line, registryWithout("too_many_paths")))
    }

    @Test
    fun a_parameterised_token_is_matched_by_the_text_before_its_payload() {
        assertEquals("""{"ok":false,"error":"parent_gone: /Old"}""", ErrorReply(error = "parent_gone: /Old").encode())
        assertFailsWith<AssertionError> { ErrorReply(error = "gone_parent: /Old").encode() }
    }

    @Test
    fun an_event_with_an_unregistered_error_fails_the_encode() {
        assertFailsWith<AssertionError> { FailedEvent(path = "/a", error = "HTTP 500").encode() }
    }

    @Test
    fun a_line_rendered_outside_encode_is_held_to_the_same_rule() {
        assertEquals("""{"ok":false,"error":"busy","n":1}""", IpcWire.checked("""{"ok":false,"error":"busy","n":1}"""))
        assertFailsWith<AssertionError> { IpcWire.checked("""{"ok":false,"error":"nope","n":1}""") }
    }

    @Test
    fun an_error_that_is_no_string_or_no_error_at_all_is_no_token() {
        val entry =
            ListEntry(
                path = "/a", size = 1, mtimeMs = 2, hydrated = false, folder = false, remoteModifiedMs = null, remoteId = null,
                etag = null, contentId = null, pendingUpload = false, error = true, excluded = false,
            )
        assertTrue("\"error\":true" in entry.encode())
        assertNull(IpcWire.unregisteredError("""{"ok":false,"error":null}"""))
        assertNull(IpcWire.unregisteredError("""{"ok":true,"status":"error"}"""))
        assertNull(IpcWire.unregisteredError("not json, \"error\""))
    }

    @Test
    fun the_completed_event_alone_keeps_its_free_text() {
        val line = CompletedEvent(path = "/a", handleId = "h1", direction = "upload", ok = false, error = "HTTP 500").encode()
        assertTrue("\"error\":\"HTTP 500\"" in line, line)
    }
}
