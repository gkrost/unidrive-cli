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
