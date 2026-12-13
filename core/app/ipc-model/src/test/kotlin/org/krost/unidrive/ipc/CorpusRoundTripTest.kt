package org.krost.unidrive.ipc

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#266: every reply line of a converted verb in the golden corpus (:app:cli's
 * src/test/resources/ipc-contract) reads into its typed reply and writes back byte for byte. The corpus test in :app:cli
 * compares parsed JSON; this one pins the bytes, so a converted reply cannot drift in field order, omission or escaping.
 */
class CorpusRoundTripTest {
    private val corpus: Path = Paths.get(checkNotNull(System.getProperty("ipcContractCorpus")) { "ipcContractCorpus not set" })

    private fun replyLines(verb: String): List<String> =
        Files.readAllLines(corpus.resolve("$verb.ndjson")).filter { it.isNotBlank() }.filterIndexed { i, _ -> i % 2 == 1 }

    private fun <T : IpcLine> assertRoundTrip(
        line: String,
        strategy: DeserializationStrategy<T>,
    ) = assertEquals(line, IpcWire.json.decodeFromString(strategy, line).encode(), "round trip of $line")

    private fun isOk(line: String): Boolean = ((IpcWire.json.parseToJsonElement(line) as JsonObject)["ok"] as JsonPrimitive).boolean

    private fun roundTripVerb(
        verb: String,
        okStrategy: DeserializationStrategy<IpcLine>,
    ) {
        val lines = replyLines(verb)
        assertTrue(lines.any { isOk(it) } && lines.any { !isOk(it) }, "$verb's corpus has a success and a refusal")
        lines.forEach { assertRoundTrip(it, if (isOk(it)) okStrategy else ErrorReply.serializer()) }
    }

    @Test
    fun every_two_field_refusal_in_the_corpus_round_trips_through_ErrorReply() {
        // reply(ok = false, ...) answers every hydration verb's refusal, so every {"ok":false,"error":...} line counts.
        val refusals =
            Files.list(corpus).use { files -> files.filter { it.toString().endsWith(".ndjson") }.toList() }
                .flatMap { f -> Files.readAllLines(f).filterIndexed { i, _ -> i % 2 == 1 } }
                .filter { (IpcWire.json.parseToJsonElement(it) as? JsonObject)?.keys == setOf("ok", "error") }
        assertTrue(refusals.size > 50, "the corpus holds the refusals (${refusals.size})")
        refusals.forEach { assertRoundTrip(it, ErrorReply.serializer()) }
    }

    /** Contract level 31 (`error.tokens:v1`): a refusal may carry `message` (the provider's redacted text beside `provider_error`); a line with one reads and writes byte for byte, and a null one stays omitted. */
    @Test
    fun an_error_reply_with_a_message_round_trips_byte_for_byte() {
        // A real corpus line of the shape: share.create's provider that shares nothing.
        val line = """{"ok":false,"error":"unsupported","message":"Provider does not support generating share links"}"""
        assertTrue(line in replyLines("share.create"), "precondition: the corpus pins the shape")
        assertRoundTrip(line, ErrorReply.serializer())

        // The generic answer of the split: provider_error with the redacted text in message.
        val providerLine = """{"ok":false,"error":"provider_error","message":"the provider answered, but not usably"}"""
        assertRoundTrip(providerLine, ErrorReply.serializer())

        // A null message is omitted, not written: the two-field refusal is the line an older client read.
        assertEquals("""{"ok":false,"error":"busy"}""", ErrorReply(error = "busy").encode())
    }

    @Test
    fun the_plain_ok_reply_is_its_corpus_line() {
        assertTrue("""{"ok":true}""" in replyLines("hydration.hydrate"))
        assertEquals("""{"ok":true}""", OkReply().encode())
    }

    @Test
    fun mkdir_replies_round_trip_byte_for_byte() {
        roundTripVerb("hydration.mkdir", MkdirReply.serializer())
        assertTrue(MkdirReply(existed = true).encode() in replyLines("hydration.mkdir"))
        assertTrue(MkdirReply().encode() in replyLines("hydration.mkdir"))
    }

    @Test
    fun stat_replies_round_trip_byte_for_byte() = roundTripVerb("hydration.stat", StatReply.serializer())

    @Test
    fun locate_replies_round_trip_byte_for_byte() {
        roundTripVerb("hydration.locate", LocateReply.serializer())
        val built =
            LocateReply(
                items =
                    listOf(
                        LocateItem.Listed(remoteId = "rid-live", path = "/docs/report.txt", isFolder = false),
                        LocateItem.Listed(remoteId = "rid-folder", path = "/docs", isFolder = true),
                        LocateItem.Trashed(remoteId = "rid-trashed"),
                        LocateItem.Unknown(remoteId = "rid-gone"),
                        LocateItem.Listed(remoteId = "rid-norow", path = null),
                    ),
            )
        assertEquals(replyLines("hydration.locate").first(), built.encode())
    }

    // gkrost/unidrive-cli#266 I5: the rest of the hydration replies. Each test reads every line of its shape in the whole corpus
    // (files and sessions) into the typed reply and writes it back byte for byte; the precondition says how many it covered.
    private fun allLines(): List<String> =
        Files.walk(corpus).use { files -> files.filter { it.toString().endsWith(".ndjson") }.sorted().toList() }
            .flatMap { Files.readAllLines(it) }
            .filter { it.isNotBlank() && it.startsWith("""{"ok":""") }

    private fun linesOfShape(
        atLeast: Int,
        shape: (JsonObject) -> Boolean,
    ): List<String> =
        allLines().filter { shape(IpcWire.json.parseToJsonElement(it) as JsonObject) }.distinct()
            .also { assertTrue(it.size >= atLeast, "the corpus holds at least $atLeast lines of the shape (${it.size})") }

    private fun roundTripShape(
        atLeast: Int,
        strategy: DeserializationStrategy<IpcLine>,
        shape: (JsonObject) -> Boolean,
    ) = linesOfShape(atLeast, shape).forEach { assertRoundTrip(it, strategy) }

    private fun JsonObject.isOk() = (this["ok"] as JsonPrimitive).boolean

    @Test
    fun last_synced_replies_round_trip_byte_for_byte() = roundTripShape(1, LastSyncedReply.serializer()) { it.isOk() && "mtime_ms" in it && it.size == 2 }

    @Test
    fun matches_local_replies_round_trip_byte_for_byte() = roundTripShape(3, MatchesLocalReply.serializer()) { it.isOk() && "result" in it && "method" in it || it.isOk() && "reason" in it && "result" in it }

    @Test
    fun open_and_create_replies_round_trip_byte_for_byte() = roundTripShape(4, OpenReply.serializer()) { it.isOk() && "cache_path" in it }

    @Test
    fun cleared_and_cancelled_replies_round_trip_byte_for_byte() {
        roundTripShape(2, ClearedReply.serializer()) { it.isOk() && "cleared" in it }
        roundTripShape(2, CancelledReply.serializer()) { it.isOk() && "cancelled" in it }
    }

    @Test
    fun handle_status_replies_round_trip_byte_for_byte() = roundTripShape(2, HandleStatusReply.serializer()) { it.isOk() && "state" in it && it.size <= 3 && "done" == (it["state"] as JsonPrimitive).content || it.isOk() && (it["state"] as? JsonPrimitive)?.content == "unknown" }

    // The corpus pins only this verb's refusals; its two successes are built here in the shape ParentGoneResolverTest reads.
    @Test
    fun parent_gone_resolve_successes_are_written_byte_for_byte() {
        assertEquals("""{"ok":true,"folder":"/Photos","action":"recreate","offered":3}""", ParentGoneResolvedReply(folder = "/Photos", action = "recreate", offered = 3).encode())
        assertEquals("""{"ok":true,"folder":"/Photos","action":"keep_local","acknowledged":0}""", ParentGoneResolvedReply(folder = "/Photos", action = "keep_local", acknowledged = 0).encode())
    }

    @Test
    fun spent_not_empty_and_name_clash_refusals_round_trip_byte_for_byte() {
        roundTripShape(1, SpentReply.serializer()) { "spent" in it }
        roundTripShape(2, NotEmptyReply.serializer()) { (it["error"] as? JsonPrimitive)?.content == "not_empty" }
        roundTripShape(2, NameClashReply.serializer()) { (it["error"] as? JsonPrimitive)?.content == "name_clash" }
    }

    @Test
    fun queued_and_sweep_replies_round_trip_byte_for_byte() {
        roundTripShape(3, QueuedReply.serializer()) { "queued" in it }
        roundTripShape(2, SweepBeganReply.serializer()) { "sweep_id" in it && it.isOk() }
        roundTripShape(1, SweepAddedReply.serializer()) { "sealed" in it }
    }

    @Test
    fun subscribe_replies_round_trip_byte_for_byte() = roundTripShape(3, SubscribedReply.serializer()) { "run_id" in it && "tail_seq" in it && it.isOk() }

    @Test
    fun list_and_view_page_replies_round_trip_byte_for_byte() {
        roundTripShape(2, ListReply.serializer()) { it.isOk() && "entries" in it && "complete" in it }
        roundTripShape(1, UnsaidListReply.serializer()) { it.isOk() && "entries" in it && "complete" !in it && "kind" !in it }
        roundTripShape(3, ViewPageReply.serializer()) { it.isOk() && "kind" in it && "entries" in it }
    }

    @Test
    fun handle_status_preserves_a_completed_line_with_unicode_line_separators() {
        val path = "/a\u0085b\u2028c\\u0041"
        val completed = CompletedEvent(path = path, handleId = "h", direction = "read", ok = true).encode()
        val reply = HandleStatusReply(state = "done", completed = IpcWire.json.parseToJsonElement(completed)).encode()
        assertEquals("""{"ok":true,"state":"done","completed":$completed}""", reply)
    }

    @Test
    fun omission_rules_of_the_hydration_leftovers_hold() {
        assertEquals("""{"ok":true,"result":"unknown","reason":"r"}""", MatchesLocalReply(result = "unknown", reason = "r").encode())
        assertEquals("""{"ok":true,"cache_path":"/c","handle_id":"h","excluded":true}""", OpenReply(cachePath = "/c", handleId = "h", excluded = true).encode())
        assertEquals("""{"ok":true,"cache_path":"/c","handle_id":"h"}""", OpenReply(cachePath = "/c", handleId = "h").encode())
        assertEquals("""{"ok":true,"cache_path":"/c","size":3}""", OpenReply(cachePath = "/c", size = 3).encode())
        assertEquals("""{"ok":false,"error":"not_empty"}""", NotEmptyReply().encode())
        assertEquals("""{"ok":true,"sealed":false,"received":2}""", SweepAddedReply(sealed = false, received = 2).encode())
        assertEquals("""{"ok":true,"entries":[],"complete":false,"listed_at_ms":null}""", ListReply(entries = emptyList(), complete = false, listedAtMs = null).encode())
        assertEquals("""{"ok":true,"kind":"k","offset":0,"entries":[],"skipped":0,"end":true,"state":"ok","as_of_ms":null}""", ViewPageReply(kind = "k", offset = 0, entries = emptyList(), skipped = 0, end = true, state = "ok", asOfMs = null).encode())
    }

    private val warningEvent = "warning"

    private fun eventSerializer(name: String): DeserializationStrategy<IpcLine> =
        when (name) {
            "hydrating" -> HydratingEvent.serializer()
            "hydrated" -> HydratedEvent.serializer()
            "dehydrated" -> DehydratedEvent.serializer()
            "skipped" -> SkippedEvent.serializer()
            "queued" -> QueuedEvent.serializer()
            "uploading" -> UploadingEvent.serializer()
            "downloading" -> DownloadingEvent.serializer()
            "stream_ready" -> StreamReadyEvent.serializer()
            "failed" -> FailedEvent.serializer()
            "completed" -> CompletedEvent.serializer()
            "paused" -> PausedEvent.serializer()
            "resumed" -> ResumedEvent.serializer()
            "scope.changed" -> ScopeChangedEvent.serializer()
            "view.invalidated" -> ViewInvalidatedEvent.serializer()
            "lost" -> LostEvent.serializer()
            "history.lost" -> HistoryLostEvent.serializer()
            "history.row" -> HistoryRowEvent.serializer()
            "refresh.done" -> RefreshDoneEvent.serializer()
            "enumerate.done" -> EnumerateDoneEvent.serializer()
            else -> error("no typed event for $name")
        }

    private fun eventName(line: String): String = ((IpcWire.json.parseToJsonElement(line) as JsonObject)["event"] as JsonPrimitive).content

    private fun roundTripEventLine(line: String) = assertRoundTrip(line, eventSerializer(eventName(line)))

    private fun eventLines(): List<String> =
        Files.list(corpus.resolve("events")).use { files -> files.filter { it.toString().endsWith(".ndjson") }.sorted().toList() }
            .flatMap { Files.readAllLines(it) }
            .filter { it.isNotBlank() }

    /** Every typed event line of the corpus reads and writes byte for byte; the `warning` lines are built by IpcProgressReporter and are not typed yet. */
    @Test
    fun every_event_line_in_the_corpus_round_trips_byte_for_byte() {
        val (warnings, typed) = eventLines().partition { eventName(it) == warningEvent }
        assertTrue(typed.size >= 25, "the corpus holds the event lines (${typed.size})")
        assertTrue(warnings.isNotEmpty(), "precondition: the warning lines are the untyped rest")
        typed.forEach { roundTripEventLine(it) }
    }
}
