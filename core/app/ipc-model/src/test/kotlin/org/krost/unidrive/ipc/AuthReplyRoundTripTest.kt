package org.krost.unidrive.ipc

import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#266 I4: the replies of the auth and transport shell write byte for byte the lines the golden corpus pins. */
class AuthReplyRoundTripTest {
    private val corpus: Path = Paths.get(checkNotNull(System.getProperty("ipcContractCorpus")) { "ipcContractCorpus not set" })

    private fun corpusLines(): List<String> =
        Files.walk(corpus).use { s -> s.filter { it.toString().endsWith(".ndjson") }.toList() }
            .flatMap { Files.readAllLines(it) }.filter { it.startsWith("{") }

    private fun assertInCorpus(line: String) = assertTrue(line in corpusLines(), "the corpus pins $line")

    @Test
    fun the_unauthenticated_status_reply_is_the_corpus_line_with_a_fixed_engine_version() {
        val line = MinimalStatusReply(protocolVersion = 2, engineVersion = "build-dependent").encode()
        assertEquals("""{"ok":true,"protocol_version":2,"engine_version":"build-dependent","auth_required":true}""", line)
        assertInCorpus(line)
    }

    @Test
    fun the_hello_step_reply_is_the_corpus_line() {
        val line = HelloStepReply(snonce = "EBESExQVFhcYGRobHB0eHw").encode()
        assertEquals("""{"ok":true,"step":1,"snonce":"EBESExQVFhcYGRobHB0eHw"}""", line)
        assertInCorpus(line)
    }

    @Test
    fun the_hello_proof_reply_names_scope_version_and_proof_in_order() {
        assertEquals(
            """{"ok":true,"scope":"read","protocol_version":2,"proof":"p"}""",
            HelloProofReply(scope = "read", protocolVersion = 2, proof = "p").encode(),
        )
    }

    @Test
    fun the_forbidden_reply_is_the_corpus_line() {
        val line = ForbiddenReply(scope = "read").encode()
        assertEquals("""{"ok":false,"error":"forbidden","scope":"read"}""", line)
        assertInCorpus(line)
    }

    @Test
    fun the_connection_and_handshake_refusals_are_the_corpus_lines() {
        assertInCorpus(ErrorReply(error = IpcErrorTokens.TooManyClients.token).encode())
        assertInCorpus(ErrorReply(error = IpcErrorTokens.AuthRequired.token).encode())
        assertEquals("""{"ok":false,"error":"auth_failed"}""", ErrorReply(error = IpcErrorTokens.AuthFailed.token).encode())
    }

    @Test
    fun the_presence_replies_are_the_corpus_lines() {
        val challenge = PresenceChallengeReply(nonce = "AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", expiresInMs = 60000).encode()
        assertEquals("""{"ok":true,"nonce":"AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","expires_in_ms":60000}""", challenge)
        assertInCorpus(challenge)
        assertEquals("""{"ok":true,"rotated":false,"anchor":"fp"}""", PresenceEnrolledReply(rotated = false, anchor = "fp").encode())
    }

    @Test
    fun a_presence_refusal_writes_enrolled_only_where_it_is_given() {
        assertEquals(
            """{"ok":false,"error":"presence_invalid","verb":"auth.logout"}""",
            PresenceRefusalReply(error = "presence_invalid", verb = "auth.logout").encode(),
        )
        assertEquals(
            """{"ok":false,"error":"presence_required","verb":"auth.logout","enrolled":false}""",
            PresenceRefusalReply(error = "presence_required", verb = "auth.logout", enrolled = false).encode(),
        )
    }

    @Test
    fun the_presence_status_member_is_unchanged() {
        assertEquals(
            """{"policy":"admin","enrolled":true}""",
            IpcWire.encode(PresenceStatus.serializer(), PresenceStatus("admin", true)),
        )
    }

    @Test
    fun handler_threw_writes_the_message_only_for_a_full_scope_connection_and_escapes_it() {
        assertEquals("""{"ok":false,"error":"handler_threw","verb":"x.y"}""", HandlerThrewReply(verb = "x.y").encode())
        val line = HandlerThrewReply(verb = "x.y", message = "a\"b\nc").encode()
        assertEquals("""{"ok":false,"error":"handler_threw","verb":"x.y","message":"a\"b\nc"}""", line)
        assertTrue(IpcWire.json.parseToJsonElement(line) is JsonObject)
    }
}
