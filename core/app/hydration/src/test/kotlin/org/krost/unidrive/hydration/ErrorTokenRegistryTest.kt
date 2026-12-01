package org.krost.unidrive.hydration

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The invariant tests of the error-token registry (gkrost/unidrive-cli#266 slice I1). The mount crate matches
 * some wire `error` values EXACTLY (`busy` answers EBUSY, `not_found` ENOENT, ...), so a token that silently
 * becomes `provider_error` or gains a suffix breaks the cross-repo contract; the tests here pin the render
 * boundary. The corpus and the literal scan are pinned in :app:cli (IpcErrorTokenCorpusTest).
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
}
