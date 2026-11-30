package org.krost.unidrive.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.engine.RemoteShrinkTripped
import org.krost.unidrive.testing.TestScratch
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1067: `docs/dev/specs/sync-progress-events.md` lists every event [IpcProgressReporter] sends with its
 * members. These tests drive the reporter over a live `sync.subscribe` connection and compare what arrives with the spec's
 * tables, so the wire and the spec cannot drift apart unnoticed. If they are removed or loosened, a new event or member can
 * reach clients with no spec row.
 */
class IpcProgressReporterSpecTest {
    private lateinit var dir: Path
    private lateinit var server: IpcServer
    private lateinit var client: SocketChannel
    private val serveJob = Job()
    private val pending = StringBuilder()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-ipc-spec-test")
        server = IpcServer(dir.resolve("s.sock"))
        server.registerHandler("sync.subscribe") { connId, _ ->
            server.scheduleAfterReply(connId) { server.registerSyncSubscriber(connId) }
            """{"ok":true}"""
        }
        server.registerConnectionCloseListener { server.unregisterSyncSubscriber(it) }
        server.start(CoroutineScope(Dispatchers.IO + serveJob))
        client = SocketChannel.open(StandardProtocolFamily.UNIX)
        client.connect(UnixDomainSocketAddress.of(dir.resolve("s.sock")))
        client.configureBlocking(false)
        client.write(ByteBuffer.wrap("""{"verb":"sync.subscribe"}""".plus("\n").toByteArray()))
        assertEquals("""{"ok":true}""", readLines(1).single())
        waitFor { server.syncSubscribersSnapshot.isNotEmpty() }
    }

    @AfterTest
    fun tearDown() {
        runCatching { client.close() }
        server.close()
        serveJob.cancel()
        runCatching { dir.toFile().deleteRecursively() }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        check(condition()) { "timed out" }
    }

    private fun readLines(count: Int): List<String> {
        val buf = ByteBuffer.allocate(8192)
        val deadline = System.currentTimeMillis() + 30_000
        while (pending.count { it == '\n' } < count && System.currentTimeMillis() < deadline) {
            buf.clear()
            if (client.read(buf) > 0) {
                buf.flip()
                pending.append(Charsets.UTF_8.decode(buf))
            } else {
                Thread.sleep(5)
            }
        }
        val lines = pending.toString().lines()
        pending.clear()
        pending.append(lines.last())
        return lines.dropLast(1).filter { it.isNotBlank() }.also { check(it.size == count) { "wanted $count lines, got $it" } }
    }

    /** What the reporter sends for every event, each optional member both present and absent. */
    private fun emitEverything(): List<JsonObject> {
        val r = IpcProgressReporter(server, "personal")
        r.emitSyncStarted()
        r.emitSyncError("failed")
        r.emitPollState("idle", 30, 4)
        r.onScanProgress("local", 12)
        r.onReconcileProgress(5, 10)
        r.onActionCount(3, 3, null)
        r.onActionCount(3, 7, "exclude_patterns")
        r.onActionCount(3, 7, null)
        r.onActionProgress(1, 3, "upload", "/a.txt")
        r.onTransferProgress("/a.txt", 10L, 20L)
        r.onSyncComplete(1, 2, 3, 400L, emptyMap(), 0)
        r.onWarning("plain")
        r.onSafeguard(SafeguardTripped(SafeguardTripped.Kind.DELETE_SUBTREE, 19, 20, 80, "/Documents", "/r"), deferred = true)
        r.onSafeguard(SafeguardTripped(SafeguardTripped.Kind.DELETE_ABSOLUTE, 99, null, 50, null, "/r"), deferred = false)
        r.onSafeguard(RemoteShrinkTripped(17, 5917, 50))
        r.onSafeguard(SyncRootChangedTripped("/old", "/new"))
        r.onSafeguard(ScopeGuardTripped(listOf("/Documents")))
        r.onSafeguard(EmptySyncRootTripped("/r", 149, 205))
        return readLines(18).map { Json.parseToJsonElement(it).jsonObject }
    }

    /** `path` of an emission: the event name, `warning[token]` for a `warning` with a token. Nested objects add `.member`. */
    private fun flatten(line: JsonObject): Map<String, JsonObject> {
        val event = line.getValue("event").jsonPrimitive.content
        val root = line["token"]?.let { "$event[${it.jsonPrimitive.content}]" } ?: event
        val out = mutableMapOf<String, JsonObject>()

        fun walk(
            path: String,
            obj: JsonObject,
        ) {
            out[path] = obj
            obj.forEach { (k, v) -> if (v is JsonObject) walk("$path.$k", v) }
        }
        walk(root, line)
        return out
    }

    private class Row(
        val path: String,
        val member: String,
        val type: String,
        val required: Boolean,
    )

    private fun specRows(): List<Row> {
        var d: Path? = Path.of("").toAbsolutePath()
        while (d != null && !Files.exists(d.resolve("docs/dev/specs/sync-progress-events.md"))) d = d.parent
        val spec = checkNotNull(d) { "docs/dev/specs/sync-progress-events.md not found above ${Path.of("").toAbsolutePath()}" }
        return Files
            .readAllLines(spec.resolve("docs/dev/specs/sync-progress-events.md"))
            .filter { it.startsWith("| `") }
            .map { line -> line.trim().trim('|').split("|").map { it.trim() }.also { require(it.size >= 4) { "malformed spec table row: $line" } } }
            .map { Row(it[0].trim('`'), it[1].trim('`'), it[2], it[3] == "yes") }
    }

    /** The members of [lines] whose JSON value is not of the spec row's `Type` (int, string, boolean, object, array of string). */
    private fun wrongTypes(
        rows: List<Row>,
        lines: List<JsonObject>,
    ): List<String> {
        fun conforms(
            type: String,
            v: JsonElement,
        ): Boolean =
            when (type) {
                "string" -> v is JsonPrimitive && v.isString
                "int" -> v is JsonPrimitive && !v.isString && v.content.toLongOrNull() != null
                "boolean" -> v is JsonPrimitive && !v.isString && v.content in setOf("true", "false")
                "object" -> v is JsonObject
                "array of string" -> v is JsonArray && v.all { it is JsonPrimitive && it.isString }
                else -> error("spec Type '$type' is not one this test knows (string, int, boolean, object, array of string)")
            }
        val envelope = rows.filter { it.path == "*" }
        val wrong = mutableListOf<String>()
        for (line in lines) {
            for ((path, obj) in flatten(line)) {
                val own = rows.filter { it.path == path && it.member != "-" } + (if ('.' in path) emptyList() else envelope)
                for (row in own) {
                    val v = obj[row.member] ?: continue
                    if (!conforms(row.type, v)) wrong += "$path.${row.member}: spec says ${row.type}, wire has $v"
                }
            }
        }
        return wrong
    }

    @Test
    fun every_member_an_emitted_event_carries_has_a_row_in_the_spec_table() {
        val rows = specRows()
        val envelope = rows.filter { it.path == "*" }.map { it.member }.toSet()
        val specMembers = rows.filter { it.member != "-" }.groupBy { it.path }.mapValues { (_, rs) -> rs.map { it.member }.toSet() }
        val unlisted = mutableListOf<String>()
        for (line in emitEverything()) {
            for ((path, obj) in flatten(line)) {
                val keys = obj.keys
                val listed = (specMembers[path] ?: emptySet()) + (if ('.' in path) emptySet() else envelope)
                unlisted += (keys - listed).map { "$path.$it" }
            }
        }
        assertEquals(emptyList(), unlisted.distinct(), "members the reporter sends that docs/dev/specs/sync-progress-events.md does not list")
    }

    @Test
    fun every_required_spec_row_is_carried_by_each_emission_of_its_event() {
        val rows = specRows()
        val envelope = rows.filter { it.path == "*" }.map { it.member }
        val missing = mutableListOf<String>()
        for (line in emitEverything()) {
            for ((path, obj) in flatten(line)) {
                val keys = obj.keys
                val required = rows.filter { it.path == path && it.required }.map { it.member } + (if ('.' in path) emptyList() else envelope)
                missing += (required - keys).map { "$path.$it" }
            }
        }
        assertEquals(emptyList(), missing.distinct(), "spec rows marked required that an emission lacks")
    }

    @Test
    fun every_spec_row_is_carried_by_some_emission() {
        val rows = specRows().filter { it.path != "*" }
        val seen = emitEverything().flatMap { flatten(it).entries }.groupBy({ it.key }, { it.value }).mapValues { (_, v) -> v.flatMap { it.keys }.toSet() }
        val stale = rows.filter { it.path !in seen || (it.member != "-" && it.member !in seen.getValue(it.path)) }.map { "${it.path}.${it.member}" }
        assertEquals(emptyList(), stale, "spec rows no emission carries (an event or member that was removed or renamed)")
    }

    @Test
    fun every_member_an_emitted_event_carries_has_the_wire_type_its_spec_row_documents() {
        assertEquals(emptyList(), wrongTypes(specRows(), emitEverything()), "members whose JSON type differs from the spec's Type column")
    }

    @Test
    fun a_member_of_another_json_type_than_its_spec_row_documents_is_reported() {
        fun line(json: String) = Json.parseToJsonElement(json).jsonObject
        val env = """"profile":"p","timestamp":"t""""
        val wrong =
            wrongTypes(
                specRows(),
                listOf(
                    line("""{"event":"poll_state",$env,"state":"idle","interval_s":"30","idle_cycles":4}"""),
                    line("""{"event":"warning",$env,"message":"m","token":"scope_guard_tripped","guard":{"persisted_scope":"/Documents"}}"""),
                    line("""{"event":"warning",$env,"message":"m","token":"scope_guard_tripped","guard":{"persisted_scope":["/a",7]}}"""),
                ),
            )
        assertEquals(
            listOf("poll_state.interval_s", "warning[scope_guard_tripped].guard.persisted_scope", "warning[scope_guard_tripped].guard.persisted_scope"),
            wrong.map { it.substringBefore(":") },
        )
    }

    @Test
    fun every_event_name_the_reporter_source_emits_is_driven_by_this_test() {
        var d: Path? = Path.of("").toAbsolutePath()
        while (d != null && !Files.exists(d.resolve("src/main/kotlin/org/krost/unidrive/sync/IpcProgressReporter.kt"))) d = d.parent
        val source = Files.readString(checkNotNull(d).resolve("src/main/kotlin/org/krost/unidrive/sync/IpcProgressReporter.kt"))
        val inSource = Regex("""emit\(\s*"([a-z_]+)"""").findAll(source).map { it.groupValues[1] }.toSet()
        val driven = emitEverything().map { it.getValue("event").jsonPrimitive.content }.toSet()
        assertEquals(inSource, driven, "IpcProgressReporter emits an event this test does not drive (add it here and to the spec)")
        assertTrue(inSource.size >= 10)
    }

    @Test
    fun message_text_is_url_redacted_single_line_and_capped_at_500() {
        val r = IpcProgressReporter(server, "personal")
        val long = "line one\nsee https://user:pw@host.example/p?sig=abc#frag " + "x".repeat(600)
        r.emitSyncError(long)
        r.onWarning(long)
        for (line in readLines(2).map { Json.parseToJsonElement(it).jsonObject }) {
            val m = line.getValue("message").jsonPrimitive.content
            assertEquals(500, m.length)
            assertTrue("\n" !in m && "pw" !in m && "sig=abc" !in m, m)
            assertTrue(m.startsWith("line one see https://host.example/p"), m)
        }
    }
}
