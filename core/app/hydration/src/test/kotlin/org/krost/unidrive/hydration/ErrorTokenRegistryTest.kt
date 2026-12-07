package org.krost.unidrive.hydration

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.ipc.IpcErrorTokens
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The invariant tests of the error-token render boundary (gkrost/unidrive-cli#266 slice I1). The mount crate matches
 * some wire `error` values EXACTLY (`busy` answers EBUSY, `not_found` ENOENT, ...), so a token that silently becomes
 * `provider_error` or gains a suffix breaks the cross-repo contract; the tests here pin the boundary. The corpus and
 * the daemon's error literals are pinned against the registry in :app:cli (IpcErrorTokenRegistryTest), the byte shape
 * of a refusal with a message in :app:ipc-model (CorpusRoundTripTest).
 */
class ErrorTokenRegistryTest {
    /**
     * The Linux mount's EBUSY case: an upload still owed its cache move holds the path, the read is refused,
     * and the wire line carries the bare token `busy` — exactly, so the mount answers EBUSY and not EIO.
     */
    @Test
    fun busy_answers_busy_on_the_wire() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.stateDb.insertHydratedEntry("/a.txt", localSize = 5)
        env.syncEngine.seedCacheContent("/a.txt", "hello")
        // A rename whose cache move cannot follow: /b.txt's cache slot is a folder with a file in it.
        val blocked = env.engine.resolveCachePath("/b.txt")
        Files.createDirectories(blocked)
        Files.writeString(blocked.resolve("in-the-way"), "x")
        assertEquals(RenameResult.Ok, env.hydration.rename("/a.txt", "/b.txt"), "precondition: the rename ran, its cache move is owed")

        val handler = HydrationIpcHandler(env.hydration)
        val reply = handler.handle("conn1", """{"verb":"hydration.open_read","handle_id":"h1","path":"/b.txt"}""")

        assertEquals("""{"ok":false,"error":"busy"}""", reply.trim(), "the mount matches `busy` exactly for EBUSY")
    }

    /** A Generic failure no longer quotes the provider in `error`: the token is `provider_error`, the URL's query and every bare credential pair of the text are redacted in `message`. */
    @Test
    fun a_generic_failure_answers_provider_error_and_a_redacted_message() = runTest {
        val fake =
            ScriptedHydration().apply {
                open =
                    OpenResult.Failed(
                        HydrationError.Generic(
                            "upstream failed: https://graph.microsoft.com/v1.0/me/drive/items/abc/content?tempauth=eyJabc and token=secret123",
                        ),
                    )
            }
        val handler = HydrationIpcHandler(fake)

        val reply = handler.handle("conn1", """{"verb":"hydration.open_read","handle_id":"h1","path":"/docs/report.txt"}""")

        assertEquals(
            """{"ok":false,"error":"provider_error",""" +
                """"message":"upstream failed: https://graph.microsoft.com/v1.0/me/drive/items/abc/content?<redacted> and token=<redacted>"}""",
            reply.trim(),
            "the provider's text moves to `message`, redacted; `error` is the generic token",
        )
    }

    /** The fifteen tokens the Linux mount matches with `==` stay bare: registered as bare, and where a [HydrationError] renders them, the token is the whole `error` with no message. `unresolvable_row` keeps its `": "`. */
    @Test
    fun the_bare_tokens_the_linux_mount_matches_exactly_stay_bare() {
        val typed =
            mapOf(
                "busy" to HydrationError.Busy,
                "not_found" to HydrationError.NotFound,
                "unknown_path" to HydrationError.UnknownPath,
                "read_only" to HydrationError.ReadOnly,
                "outside_scope" to HydrationError.OutOfScope,
                "invalid_path" to HydrationError.InvalidPath,
                "paused" to HydrationError.Paused,
                "path_is_folder" to HydrationError.PathIsFolder,
                "path_is_file" to HydrationError.PathIsFile,
            )
        // The six the handler answers as literal tokens (mount verbs: mkdir, rmdir, create, rename).
        val literalOnly = listOf("parent_not_found", "not_empty", "path_exists", "old_path_not_found", "new_parent_not_found", "new_path_exists")
        listOf(typed.keys, literalOnly).flatten().forEach { token ->
            val entry = assertNotNull(IpcErrorTokens.of(token), "$token is in the registry")
            assertFalse(entry.parameterised, "$token must stay bare for the mount crate's exact match")
        }
        typed.forEach { (token, error) ->
            val wire = error.toWire()
            assertEquals(token, wire.error, "$token is the whole error, no suffix")
            assertEquals(null, wire.message, "$token carries no message member")
        }
        // unresolvable_row keeps its ": ": the payload rides in error, and a client matches the prefix.
        val unresolvable = HydrationError.UnresolvableRow("a folder is at the path").toWire()
        assertEquals("unresolvable_row: a folder is at the path", unresolvable.error)
        assertTrue(IpcErrorTokens.ofWireError(unresolvable.error)!!.parameterised, "unresolvable_row is the parameterised token it has always been")
    }

    /** gkrost/unidrive-cli#1332: the encode-site registry check (IpcWire) needs JVM assertions; without them this module's tests check nothing. */
    @Test
    fun the_encode_check_is_on_in_the_hydration_tests() {
        assertTrue(org.krost.unidrive.ipc.IpcWire::class.java.desiredAssertionStatus(), "the test task runs with -ea")
    }

    /**
     * gkrost/unidrive-cli#1332: `hydration.last_synced` of a row the engine knows but holds no local time for answers `no_mtime`,
     * a token the engine passes through LastSyncedResult; the encode-site check holds it to the registry.
     */
    @Test
    fun last_synced_of_a_row_without_a_local_time_answers_no_mtime() = runTest {
        val env = HydrationTestEnv(recoveryUploadScope = this)
        env.stateDb.insertUnhydratedEntry("/cloud-only.txt", remoteSize = 5)

        val reply = HydrationIpcHandler(env.hydration).handle("conn1", """{"verb":"hydration.last_synced","path":"/cloud-only.txt"}""")

        assertEquals("""{"ok":false,"error":"no_mtime"}""", reply.trim())
    }
}
