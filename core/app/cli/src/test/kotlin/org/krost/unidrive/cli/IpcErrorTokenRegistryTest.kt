package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.ipc.IpcErrorTokens
import org.krost.unidrive.ipc.IpcWire
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The registry guards of the error-token invariant (gkrost/unidrive-cli#266 slice I1): every `error` the corpus pins
 * and every `error = "…"` literal in the daemon's main sources is a token of [IpcErrorTokens]. A new token nobody
 * registered — or a free text where a token belongs — fails here instead of reaching the wire unnamed. The render
 * boundary itself (bare stays bare, Generic answers provider_error) is pinned in :app:hydration
 * (ErrorTokenRegistryTest); the byte shape of a refusal with a message in :app:ipc-model (CorpusRoundTripTest).
 *
 * The literal scan sees only `error = "…"`. A token that reaches a reply through a typed reply's default, a constant, a
 * helper such as `refusal("x")` or another module's error type (`LifecycleError`, `HistoryRetryOutcome.Refused`) is
 * checked where the line is encoded (gkrost/unidrive-cli#1332): [IpcWire] fails any test that encodes an unregistered
 * `error`, which makes every handler and corpus test of the daemon a registry check (IpcWireErrorTokenCheckTest in
 * :app:ipc-model pins the check itself).
 */
class IpcErrorTokenRegistryTest {
    private val json = Json { ignoreUnknownKeys = true }

    // The corpus: every verb, auth, connection, events and sessions fixture of ipc-contract.
    private fun corpusFiles(): List<File> {
        val dir = Paths.get(checkNotNull(javaClass.getResource("/ipc-contract")).toURI())
        return Files.walk(dir).use { stream -> stream.filter { it.fileName.toString().endsWith(".ndjson") }.map { it.toFile() }.toList() }
    }

    @Test
    fun every_corpus_error_is_a_registry_token() {
        val offenders = mutableListOf<Pair<String, String>>()
        var checked = 0
        corpusFiles().forEach { file ->
            Files.readAllLines(file.toPath()).filter { it.isNotBlank() }.forEach { line ->
                val element = runCatching { json.parseToJsonElement(line) }.getOrNull() as? JsonObject ?: return@forEach
                val error = element["error"] as? kotlinx.serialization.json.JsonPrimitive ?: return@forEach
                if (!error.isString) return@forEach // hydration.list entries carry `error` as a flag, not a token
                checked++
                val wireError = error.jsonPrimitive.content
                val token = IpcErrorTokens.ofWireError(wireError)
                if (token == null) offenders += file.name to wireError
            }
        }
        assertTrue(checked > 300, "the corpus holds string error values (was $checked)")
        assertEquals(emptyList(), offenders, "every corpus error's token is in the registry (IpcErrorTokens)")
    }

    // The one `error = "…"` literal that is not a wire token: PassGate's internal EnumerateResult answer for a pass
    // that ended without a result. The handlers never render EnumerateResult.error as a wire error — a failed pass
    // answers provider_error with the redacted text in `message` — so the text stays engine-side.
    private val nonWireLiterals: Set<Pair<String, String>> = setOf("PassGate.kt" to "the enumeration did not finish")

    // A literal without interpolation or `$` — the shapes a second unregistered token would take.
    private val errorLiteral = Regex("""error\s*=\s*"([^"$]+)"""")

    private fun mainSources(): List<File> =
        listOf("app", "providers")
            .flatMap { File(core, it).listFiles().orEmpty().toList() }
            .map { File(it, "src/main") }
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }

    // The test task runs in the module directory (see SyncStateLiteralKeyGuardTest), so `../..` is `core`.
    private val core = File("../..").canonicalFile

    @Test
    fun every_error_literal_in_the_daemon_code_is_a_registry_token() {
        val sources = mainSources()
        // A wrong working directory would make the walk empty and the guard pass on nothing.
        val names = sources.map { it.name }.toSet()
        assertTrue("HydrationIpcHandler.kt" in names && "DaemonRuntime.kt" in names, "walked $core")
        val offenders =
            sources.flatMap { file ->
                errorLiteral.findAll(file.readText()).map { file.name to it.groupValues[1] }
            }
                .filterNot { (_, token) -> IpcErrorTokens.of(token) != null }
                .filterNot { it in nonWireLiterals }
                .distinct()
        assertEquals(emptyList(), offenders, "every error = \"…\" literal is a registry token (IpcErrorTokens)")
    }

    @Test
    fun the_encode_check_is_on_in_the_daemon_tests() {
        assertTrue(IpcWire::class.java.desiredAssertionStatus(), "the test task runs with -ea, or no handler test checks its tokens")
    }

    // gkrost/unidrive-cli#1332: the check holds a pass-through token as it holds a literal. A real handler's refusal, its token a
    // helper's argument the literal scan never matched, is flagged once that token is left out of the registry.
    @Test
    fun a_handler_refusal_whose_token_leaves_the_registry_fails_the_encode_check() =
        kotlinx.coroutines.runBlocking {
            val handler = ScopeRpcHandler(null, persist = {}, listRoot = { emptyList() })
            val line = handler.set("""{"verb":"scope.set","included":["/A"],"version":1}""")
            assertEquals("""{"ok":false,"error":"invalid_version"}""", line)
            assertEquals(null, IpcWire.unregisteredError(line))
            val withoutIt: (String) -> Boolean = { it != "invalid_version" && IpcErrorTokens.ofWireError(it) != null }
            assertEquals("invalid_version", IpcWire.unregisteredError(line, withoutIt))
        }

    @Test
    fun the_scan_exception_is_still_where_the_allowlist_names_it() {
        val passGate = mainSources().single { it.name == "PassGate.kt" }
        assertTrue("the enumeration did not finish" in passGate.readText(), "the internal literal moved or went: drop it from the allowlist")
    }
}
