package org.krost.unidrive.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/**
 * The read scope's provider budget (gkrost/unidrive-cli#1119) at the gate ([IpcAuth.Session.gate]), over a real socket:
 * a read-scope client past its budget is refused `rate_limited` with `retry_after_ms`, a full-scope client is never
 * counted, the budget is per connection, and every other verb is answered exactly as before. The windows themselves
 * are unit-tested in [IpcReadBudgetTest]; the corpus pins the refusal's line (auth/read-budget.ndjson).
 */
class IpcReadBudgetGateTest {
    private lateinit var dir: Path
    private lateinit var profileDir: Path
    private lateinit var socketPath: Path
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val servers = CopyOnWriteArrayList<IpcServer>()

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("ipc-read-budget")
        profileDir = Files.createDirectories(dir.resolve("p"))
        socketPath = dir.resolve("d.sock")
    }

    @AfterTest
    fun tearDown() {
        servers.forEach { runCatching { it.close() } }
        scope.cancel()
        dir.toFile().deleteRecursively()
    }

    private val endpoint get() = IpcEndpoint(socketPath, profileDir, "p1")

    private fun startServer() {
        IpcAuth.issue(profileDir, "p1", "test-engine")
        val auth =
            IpcAuth(
                "p1",
                IpcAuth.readToken(IpcAuth.tokenFile(profileDir, IpcAuth.Scope.FULL)),
                IpcAuth.readToken(IpcAuth.tokenFile(profileDir, IpcAuth.Scope.READ)),
                "test-engine",
            )
        val server = IpcServer(socketPath, auth = auth)
        server.registerHandler("hydration.locate") { _, _ -> """{"ok":true,"rows":[]}""" }
        server.registerHandler("hydration.open_read") { _, _ -> """{"ok":true,"served":true}""" }
        server.registerHandler("scope.get") { _, _ -> """{"ok":true,"scope":{"included":[]}}""" }
        server.registerHandler("hydration.list") { _, _ -> """{"ok":true,"entries":[]}""" }
        server.start(scope)
        servers.add(server)
    }

    private fun SocketChannel.send(line: String) {
        val b = ByteBuffer.wrap((line + "\n").toByteArray(Charsets.UTF_8))
        while (b.hasRemaining()) write(b)
    }

    private fun SocketChannel.line(timeoutMs: Long = 5_000): String {
        val out = java.io.ByteArrayOutputStream()
        val deadline = System.currentTimeMillis() + timeoutMs
        val one = ByteBuffer.allocate(1)
        while (System.currentTimeMillis() < deadline) {
            one.clear()
            when (read(one)) {
                -1 -> error("the server closed the connection")
                0 -> Thread.sleep(2)
                else -> {
                    if (one.get(0) == '\n'.code.toByte()) return out.toString(Charsets.UTF_8)
                    out.write(one.get(0).toInt())
                }
            }
        }
        error("no reply within ${timeoutMs}ms; got so far: $out")
    }

    private fun SocketChannel.ask(line: String): String = send(line).let { line() }

    private fun obj(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

    private fun reader(): SocketChannel =
        IpcAuthClient.connect(endpoint, IpcAuth.Scope.READ).also { it.configureBlocking(false) }

    private fun writer(): SocketChannel =
        IpcAuthClient.connect(endpoint, IpcAuth.Scope.FULL).also { it.configureBlocking(false) }

    private val openRead = """{"verb":"hydration.open_read","path":"/a.txt"}"""

    private fun locate(ids: Int) = """{"verb":"hydration.locate","ids":[${(1..ids).joinToString(",") { "\"r-$it\"" }}]}"""

    // Invariant: policy off (no presence set here) and the budget leave every other verb untouched — the verbs the
    // budget does not count are answered by their handlers as before, however often they are asked, and a refusal of
    // the counted verbs never changes another verb's answer.
    @Test
    fun policy_off_and_the_budget_leave_every_other_verb_untouched() {
        startServer()
        reader().use { ch ->
            repeat(IpcReadBudget.OPEN_READ_PER_MINUTE + 10) {
                assertEquals("""{"ok":true,"entries":[]}""", ch.ask("""{"verb":"hydration.list","prefix":"/"}"""))
                assertEquals("""{"ok":true,"scope":{"included":[]}}""", ch.ask("""{"verb":"scope.get"}"""))
            }
            // Spend the open_read budget: the untouched verbs still answer as before, and never rate_limited.
            repeat(IpcReadBudget.OPEN_READ_PER_MINUTE) { assertEquals("""{"ok":true,"served":true}""", ch.ask(openRead)) }
            assertEquals("rate_limited", obj(ch.ask(openRead)).getValue("error").jsonPrimitive.content)
            assertEquals("""{"ok":true,"entries":[]}""", ch.ask("""{"verb":"hydration.list","prefix":"/"}"""))
            assertEquals("""{"ok":true,"scope":{"included":[]}}""", ch.ask("""{"verb":"scope.get"}"""))
        }
    }

    // Invariant: a read-scope client past the locate budget is refused rate_limited with a retry_after_ms, and the
    // connection stays open and authenticated (a retry within the budget still reaches its handler).
    @Test
    fun a_read_scope_client_past_the_locate_budget_is_refused_with_rate_limited() {
        startServer()
        reader().use { ch ->
            assertEquals("""{"ok":true,"rows":[]}""", ch.ask(locate(600)), "the budget-sized request is served")
            val refused = obj(ch.ask(locate(1)))
            assertEquals(JsonPrimitive(false), refused["ok"])
            assertEquals("rate_limited", refused.getValue("error").jsonPrimitive.content)
            val wait = refused.getValue("retry_after_ms").jsonPrimitive.content.toLong()
            assertTrue(wait in 1L..IpcReadBudget.WINDOW_MS, "retry_after_ms is the window's remainder, got $wait")
            // The refusal is a reply, not a close: the connection is still served within the remaining budget.
            assertEquals("""{"ok":true,"entries":[]}""", ch.ask("""{"verb":"hydration.list","prefix":"/"}"""))
        }
    }

    // Invariant: a read-scope client past the open_read budget is refused rate_limited on the 31st download.
    @Test
    fun a_read_scope_client_past_the_open_read_budget_is_refused() {
        startServer()
        reader().use { ch ->
            repeat(IpcReadBudget.OPEN_READ_PER_MINUTE) {
                assertEquals("""{"ok":true,"served":true}""", ch.ask(openRead))
            }
            val refused = obj(ch.ask(openRead))
            assertEquals("rate_limited", refused.getValue("error").jsonPrimitive.content)
            val wait = refused.getValue("retry_after_ms").jsonPrimitive.content.toLong()
            assertTrue(wait in 1L..IpcReadBudget.WINDOW_MS, "retry_after_ms is the window's remainder, got $wait")
        }
    }

    // Invariant: a full-scope client is not affected — the mount's own locate and open_read calls are never counted,
    // however many a minute.
    @Test
    fun a_full_scope_client_is_not_affected() {
        startServer()
        writer().use { ch ->
            assertEquals("""{"ok":true,"rows":[]}""", ch.ask(locate(601)), "a single request past the read budget is served")
            repeat(IpcReadBudget.OPEN_READ_PER_MINUTE + 10) {
                assertEquals("""{"ok":true,"served":true}""", ch.ask(openRead))
            }
            assertEquals("""{"ok":true,"rows":[]}""", ch.ask(locate(600)), "still served after what would refuse a read client")
        }
    }

    // Invariant: the budget is per connection — one read connection spending its window cannot spend another's, so a
    // client over its budget waits alone (counting per daemon, the red mutation, refuses the second connection here).
    @Test
    fun the_budget_is_per_connection() {
        startServer()
        reader().use { first ->
            reader().use { second ->
                repeat(IpcReadBudget.OPEN_READ_PER_MINUTE) {
                    assertEquals("""{"ok":true,"served":true}""", first.ask(openRead))
                }
                assertEquals("rate_limited", obj(first.ask(openRead)).getValue("error").jsonPrimitive.content)
                assertEquals("""{"ok":true,"served":true}""", second.ask(openRead), "the second connection's first download is served")
                repeat(IpcReadBudget.OPEN_READ_PER_MINUTE - 1) {
                    assertEquals("""{"ok":true,"served":true}""", second.ask(openRead))
                }
                assertEquals("rate_limited", obj(second.ask(openRead)).getValue("error").jsonPrimitive.content)
                assertEquals("""{"ok":true,"entries":[]}""", first.ask("""{"verb":"hydration.list","prefix":"/"}"""))
            }
        }
    }

    // Invariant: scope.get keeps its ten seconds — the budget never counts it (the 10 s listing cache is the
    // handler's, unchanged), so a read client that asks the scope repeatedly is served as before.
    @Test
    fun scope_get_keeps_its_ten_seconds() {
        startServer()
        reader().use { ch ->
            repeat(2 * IpcReadBudget.OPEN_READ_PER_MINUTE + 1) {
                assertEquals("""{"ok":true,"scope":{"included":[]}}""", ch.ask("""{"verb":"scope.get"}"""))
            }
        }
    }
}
