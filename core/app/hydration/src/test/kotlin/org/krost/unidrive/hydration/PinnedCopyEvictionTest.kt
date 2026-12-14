package org.krost.unidrive.hydration

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.krost.unidrive.engine.MountHost
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/universal-drive-core#1450: a pinned row keeps its cache copy. The budget pass classifies a batch of rows it read
 * earlier; a pin can come in between that read and the delete, so the locked re-check under the path's hydration lock
 * must see the pin too. The start sweep, which runs while the daemon already answers `hydration.pin`, keeps a pinned copy.
 */
class PinnedCopyEvictionTest {
    private class Env(val provider: MemProvider, val db: StateDatabase, val engine: MountHost)

    private fun freshEnv(): Env {
        val provider = MemProvider()
        val db = StateDatabase(TestScratch.directory("ud-1450-db").resolve("state.db"))
        db.initialize()
        val engine =
            testHost(
                provider = provider,
                db = db,
                syncRoot = TestScratch.directory("ud-1450-root"),
                cacheRoot = TestScratch.directory("ud-1450-cache"),
                cacheKey = "ud-1450-isolated-profile",
            )
        return Env(provider, db, engine)
    }

    private fun Env.seedAndHydrate(vararg names: String) {
        names.forEachIndexed { i, name -> provider.seed("/$name", ByteArray(1000) { (i + it).toByte() }) }
        runBlocking {
            MountEngine.over(engine).enumerateRemoteIntoState(true)
            for (name in names) engine.ensureHydrated("/$name")
        }
    }

    private fun Env.pin(path: String) = db.upsertEntry(assertNotNull(db.getEntry(path)).copy(isPinned = true))

    private fun Env.hydration(scope: TestScope) =
        HydrationImpl(
            engine,
            db,
            recoveryUploadScope = scope,
            cacheMaxBytes = HydrationImpl.CACHE_DISABLED_BYTES,
            cacheAccessGraceMs = 0,
            evictionDelayMs = 0,
            evictionMinIntervalMs = 0,
        )

    @Test
    fun `a copy whose row was pinned after the pass read it is kept by the locked re-check`() {
        val env = freshEnv()
        env.seedAndHydrate("a.bin")
        // The pass read the row unpinned and judged the copy disposable; the pin lands before the delete.
        env.pin("/a.bin")
        val freed = runBlocking { MountEngine.over(env.engine).evictCacheCopy("/a.bin") }
        assertNull(freed, "nothing is evicted")
        assertTrue(Files.exists(env.engine.resolveCachePath("/a.bin")), "the pinned row's copy stays")
    }

    @Test
    fun `a pinned row survives the start sweep, an unpinned one does not`() =
        runTest {
            val env = freshEnv()
            env.seedAndHydrate("a.bin", "b.bin")
            env.pin("/b.bin")
            env.hydration(this).sweepCache()
            assertFalse(Files.exists(env.engine.resolveCachePath("/a.bin")), "the disabled cache reclaims at start")
            assertTrue(Files.exists(env.engine.resolveCachePath("/b.bin")), "a pinned row's copy survives the start sweep")
        }
}
