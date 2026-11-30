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
}
