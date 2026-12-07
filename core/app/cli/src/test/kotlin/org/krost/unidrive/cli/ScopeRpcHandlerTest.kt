package org.krost.unidrive.cli

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.engine.ScopeSwap
import org.krost.unidrive.hydration.HydrationEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#860: the wire side of `scope.set` over a scripted engine swap. */
class ScopeRpcHandlerTest {
    private fun effect(unsynced: List<String>, count: Int) =
        ScopeSwap.Effect(
            leaving = listOf("/B"), leavingMore = 0, entering = emptyList(), folders = 1, placeholders = 3, offlineCopies = 0,
            unsynced = unsynced, unsyncedCount = count, reEnumerate = false,
        )

    private class Scripted(
        val outcome: ScopeSwap.Outcome,
        val effect: ScopeSwap.Effect,
    ) : ScopeControl {
        val persisted = mutableListOf<List<String>>()

        override fun current(): List<String> = emptyList()

        override fun plan(scope: List<String>): ScopeSwap.Effect = effect

        override suspend fun apply(
            scope: List<String>,
            persist: (List<String>) -> Unit,
        ): ScopeSwap.Outcome = outcome
    }

    @Test
    fun the_held_row_writing_verbs_are_hydration_verbs_the_daemon_registers() {
        assertTrue(org.krost.unidrive.hydration.HydrationIpcHandler.VERBS.containsAll(ROW_WRITING_VERBS), "a misspelt verb would run unheld: $ROW_WRITING_VERBS")
    }

    @Test
    fun scope_set_refusal_names_the_count_and_the_first_unsynced_paths() =
        runBlocking {
            val first = (1..ScopeSwap.UNSYNCED_PATHS_CAP).map { "/B/draft-$it.txt" }
            val refused = effect(first, count = 12)
            val events = mutableListOf<HydrationEvent>()
            val handler = ScopeRpcHandler(Scripted(ScopeSwap.Outcome.Refused(refused), refused), persist = {}, listRoot = { emptyList() }, publish = { events += it })
            val version = ScopeSwap.versionOf(emptyList())

            for (dryRun in listOf(true, false)) {
                val reply = Json.parseToJsonElement(handler.set("""{"verb":"scope.set","included":["/A"],"version":"$version","dry_run":$dryRun}""")).jsonObject
                assertEquals("unsynced_in_removed_scope", reply.getValue("error").jsonPrimitive.content, "dry_run=$dryRun: $reply")
                val unsynced = reply.getValue("effect").jsonObject.getValue("unsynced").jsonObject
                assertEquals(12, unsynced.getValue("count").jsonPrimitive.int, "every local-only file is counted")
                assertEquals(first, unsynced.getValue("paths").jsonArray.map { it.jsonPrimitive.content }, "the first ones are named")
            }
            assertTrue(events.isEmpty(), "a refused change sends no scope.changed")
        }

    // gkrost/unidrive-cli#1332: the refusals below reach the wire through a helper or a LifecycleError of config.toml's writer,
    // so the encode-site check holds each to the registry.

    // A swap that hands the new set to config.toml's writer, which refuses it in every test here.
    private class Persisting : ScopeControl {
        override fun current(): List<String> = emptyList()

        override fun plan(scope: List<String>): ScopeSwap.Effect = error("not planned")

        override suspend fun apply(
            scope: List<String>,
            persist: (List<String>) -> Unit,
        ): ScopeSwap.Outcome {
            persist(scope)
            error("the writer was expected to refuse")
        }
    }

    private fun errorOf(reply: String) = Json.parseToJsonElement(reply).jsonObject.getValue("error").jsonPrimitive.content

    private val version = ScopeSwap.versionOf(emptyList())

    private fun setRequest() = """{"verb":"scope.set","included":["/A"],"version":"$version"}"""

    @Test
    fun scope_set_with_a_version_that_is_no_string_is_invalid_version() =
        runBlocking {
            val handler = ScopeRpcHandler(Persisting(), persist = { error("nothing may be written") }, listRoot = { emptyList() })
            assertEquals("invalid_version", errorOf(handler.set("""{"verb":"scope.set","included":["/A"],"version":1}""")))
        }

    @Test
    fun scope_get_whose_cloud_root_cannot_be_listed_is_listing_failed() =
        runBlocking {
            val handler = ScopeRpcHandler(Persisting(), persist = {}, listRoot = { throw java.io.IOException("offline") })
            assertEquals("listing_failed", errorOf(handler.get("""{"verb":"scope.get","list_excluded":true}""")))
        }

    @Test
    fun scope_set_whose_config_write_fails_is_write_failed() =
        runBlocking {
            val handler = ScopeRpcHandler(Persisting(), persist = { throw java.io.IOException("disk full") }, listRoot = { emptyList() })
            assertEquals("write_failed", errorOf(handler.set(setRequest())))
        }

    @Test
    fun scope_set_answers_the_token_of_the_config_writer_refusal() =
        runBlocking {
            val dir = org.krost.unidrive.testing.TestScratch.directory("scope-set-config-refusals")
            val config = dir.resolve("config.toml")
            val handler = ScopeRpcHandler(Persisting(), persist = { ScopeConfig.writeScope(config, "work", it) }, listRoot = { emptyList() })
            try {
                val cases =
                    listOf(
                        "[providers.work\ntype = " to "config_invalid",
                        "[providers.other]\ntype = \"localfs\"\nroot_path = \"/o\"\n" to "profile_not_found",
                        "[providers.work]\ntype = \"localfs\"\nroot_path = \"/r\"\nsync_path = [\n  \"/a\",\n  \"/b\",\n]\n" to "unsupported_layout",
                    )
                for ((text, token) in cases) {
                    java.nio.file.Files.writeString(config, text)
                    assertEquals(token, errorOf(handler.set(setRequest())), text)
                    assertEquals(text, java.nio.file.Files.readString(config), "a refused set leaves config.toml as it was")
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
}
