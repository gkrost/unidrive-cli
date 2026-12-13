package org.krost.unidrive.ipc

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The replies of the CLI handlers (vault, pause, metrics, enumerate, ignore, auth.logout) read and write byte for byte
 * the lines the golden corpus pins, in the verb fixtures and in the sessions.
 */
class CliReplyRoundTripTest {
    private val corpus: Path = Paths.get(checkNotNull(System.getProperty("ipcContractCorpus")) { "ipcContractCorpus not set" })

    private fun repliesOf(verb: String): List<String> {
        val files = Files.walk(corpus).use { s -> s.filter { it.toString().endsWith(".ndjson") }.toList() }
        return files.flatMap { f ->
            Files.readAllLines(f).filter { it.isNotBlank() }.chunked(2).filter { it.size == 2 }
                .filter { (request, _) -> verbOf(request) == verb }
                .map { it[1] }
        }
    }

    private fun verbOf(request: String): String? =
        ((IpcWire.json.parseToJsonElement(request) as? JsonObject)?.get("verb") as? JsonPrimitive)?.contentOrNull

    private fun keys(line: String): Set<String> = (IpcWire.json.parseToJsonElement(line) as JsonObject).keys

    private fun isRefusal(line: String) = (IpcWire.json.parseToJsonElement(line) as JsonObject)["ok"].toString() == "false"

    // The handler's refusal, or null for a line of the auth shell (`forbidden`, `presence_required`), which the transport answers.
    private fun refusal(line: String): DeserializationStrategy<IpcLine>? =
        ErrorReply.serializer().takeIf { setOf("ok", "error", "message").containsAll(keys(line)) }

    // Round-trips every line pick knows a type for, at least one, and returns how many that were.
    private fun roundTrip(
        verb: String,
        pick: (String) -> DeserializationStrategy<IpcLine>?,
    ): Int {
        val lines = repliesOf(verb)
        assertTrue(lines.isNotEmpty(), "$verb has corpus lines")
        val typed =
            lines.count { line ->
                val strategy = pick(line) ?: return@count false
                assertEquals(line, IpcWire.json.decodeFromString(strategy, line).encode(), "round trip of $line")
                true
            }
        assertTrue(typed > 0, "$verb has a typed corpus line")
        return typed
    }

    @Test
    fun vault_unlock_and_lock_replies_round_trip_byte_for_byte() {
        for (verb in listOf("vault.unlock", "vault.lock")) {
            roundTrip(verb) { if (isRefusal(it)) refusal(it) else OkReply.serializer() }
        }
    }

    @Test
    fun vault_internxt_password_replies_round_trip_byte_for_byte() {
        val set = roundTrip("vault.internxt_password.set") { if (isRefusal(it)) refusal(it) else InternxtPasswordSetReply.serializer() }
        assertTrue(set >= 7)
        roundTrip("vault.internxt_password.clear") { if (isRefusal(it)) refusal(it) else InternxtPasswordClearReply.serializer() }
        assertEquals("""{"ok":true,"removed":false}""", InternxtPasswordClearReply(removed = false).encode())
        // #1494: the optional `stale_marker` is absent from the line an older client always read.
        assertEquals("""{"ok":true}""", InternxtPasswordSetReply().encode())
        assertEquals("""{"ok":true,"stale_marker":true}""", InternxtPasswordSetReply(staleMarker = true).encode())
        assertEquals("""{"ok":true,"removed":true,"stale_marker":true}""", InternxtPasswordClearReply(removed = true, staleMarker = true).encode())
    }

    @Test
    fun pause_and_resume_replies_round_trip_byte_for_byte() {
        roundTrip("daemon.pause") { if (isRefusal(it)) refusal(it) else PauseReply.serializer() }
        roundTrip("daemon.resume") { if (isRefusal(it)) refusal(it) else OkReply.serializer() }
        assertEquals(
            """{"ok":true,"paused":{"reason":"user","since_ms":1,"auto":false,"until_ms":2}}""",
            PauseReply(paused = PausedState("user", 1, false, 2)).encode(),
        )
    }

    @Test
    fun metrics_query_replies_round_trip_byte_for_byte() {
        val count = roundTrip("metrics.query") { if (isRefusal(it)) refusal(it) else MetricsQueryReply.serializer() }
        assertTrue(count >= 8, "the sessions are covered ($count)")
        assertTrue(repliesOf("metrics.query").any { "\"series\":[{" in it }, "a reply with series rows is pinned")
    }

    @Test
    fun enumerate_replies_round_trip_byte_for_byte() {
        roundTrip("sync.enumerate") { if (isRefusal(it)) refusal(it) else EnumerateStartedReply.serializer() }
        assertEquals(
            """{"ok":false,"error":"busy","message":"enumeration already running (job_id=x)"}""",
            ErrorReply(error = "busy", message = "enumeration already running (job_id=x)").encode(),
        )
    }

    @Test
    fun ignore_explain_replies_round_trip_byte_for_byte() {
        val count =
            roundTrip("ignore.explain") {
                when {
                    isRefusal(it) && "max" in keys(it) -> TooManyPathsReply.serializer()
                    isRefusal(it) -> refusal(it)
                    "results" in keys(it) -> IgnoreBatchReply.serializer()
                    else -> IgnoreVerdict.serializer()
                }
            }
        assertTrue(count >= 8)
        assertEquals("""{"ok":false,"error":"too_many_paths","max":1000}""", TooManyPathsReply(max = 1000).encode())
        assertEquals(
            """{"ok":true,"results":[{"path":null,"error":"invalid_path"}]}""",
            IgnoreBatchReply(results = listOf(IgnoreItemRefusal(path = null, error = "invalid_path"))).encode(),
        )
    }

    @Test
    fun auth_logout_replies_round_trip_byte_for_byte() {
        val count =
            roundTrip("auth.logout") {
                when {
                    isRefusal(it) && "pending" in keys(it) -> UploadsPendingReply.serializer()
                    isRefusal(it) -> refusal(it)
                    else -> AuthLogoutReply.serializer()
                }
            }
        assertTrue(count >= 2)
        assertEquals(
            """{"ok":false,"error":"uploads_pending","pending":2,"failed":1,"paths":["/a","/b"]}""",
            UploadsPendingReply(pending = 2, failed = 1, paths = listOf("/a", "/b")).encode(),
        )
        assertEquals(
            """{"ok":true,"revoked":true,"revocation":"revoked","credentials_removed":true}""",
            AuthLogoutReply(revoked = true, revocation = "revoked", credentialsRemoved = true).encode(),
        )
        assertEquals(
            """{"ok":false,"error":"internal_error","message":"unexpected failure: X"}""",
            ErrorReply(error = "internal_error", message = "unexpected failure: X").encode(),
        )
    }
}
