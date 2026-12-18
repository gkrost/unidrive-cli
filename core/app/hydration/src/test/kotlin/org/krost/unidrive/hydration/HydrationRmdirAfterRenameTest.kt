package org.krost.unidrive.hydration

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.engine.MountHost
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * gkrost/universal-drive-core#1587: `rm -rf` right after a rename through the mount was refused `not_empty
 * reason=remote_unobserved`, the child being the renamed file. The provider here keys its items by their path, as S3 does:
 * a move is a copy to the new key, so the moved item comes back with a new id, and a delete by id goes by the key the id
 * names. The renamed row kept the old key, so the unlink `rm` sent deleted that key (gone already, a success) and left the
 * object at the new key standing; the folder delete's listing then named it as a child no row holds.
 */
class HydrationRmdirAfterRenameTest {
    private class Env {
        val provider = MemProvider().apply { deleteByKeyId = true }
        val db = StateDatabase(dbPath = TestScratch.directory("ud-1587-db").resolve("state.db"), inMemory = true)
        val engine: MountHost
        val mount: MountEngine

        init {
            db.initialize()
            engine =
                testHost(
                    provider = provider,
                    db = db,
                    syncRoot = TestScratch.directory("ud-1587-sync"),
                    cacheRoot = TestScratch.directory("ud-1587-cache"),
                )
            mount = MountEngine.over(engine)
        }
    }

    @Test
    fun `a file renamed through the mount takes the moved item's id`() = runTest {
        val env = Env()
        env.provider.seedFolder("/R")
        env.provider.seed("/R/x.bin", "x bytes".toByteArray())
        env.mount.enumerateRemoteIntoState(reset = false)
        val hydration = HydrationImpl(env.engine, env.db, recoveryUploadScope = this)

        assertEquals(RenameResult.Ok, hydration.rename("/R/x.bin", "/R/x.bin.renamed"))

        assertEquals("id-/R/x.bin.renamed", assertNotNull(env.db.getEntry("/R/x.bin.renamed")).remoteId)
    }

    @Test
    fun `rm -rf right after a rename through the mount removes the tree`() = runTest {
        val env = Env()
        env.provider.seedFolder("/R")
        env.provider.seed("/R/x.bin", "x bytes".toByteArray())
        env.mount.enumerateRemoteIntoState(reset = false)
        val hydration = HydrationImpl(env.engine, env.db, recoveryUploadScope = this)
        assertEquals(true, assertIs<ListResult.Ok>(hydration.list("/R")).complete, "precondition: the folder was listed whole")

        assertEquals(RenameResult.Ok, hydration.rename("/R/x.bin", "/R/x.bin.renamed"))
        // rm -rf: readdir, unlink every entry, then a plain rmdir of the folder.
        assertEquals(
            listOf("x.bin.renamed"),
            assertIs<ListResult.Ok>(hydration.list("/R")).entries.map { it.path.substringAfterLast('/') },
        )
        assertEquals(UnlinkResult.Ok, hydration.unlink("/R/x.bin.renamed"))
        testScheduler.advanceUntilIdle()

        assertEquals(RmdirResult.Ok, hydration.rmdir("/R", recursive = false))
        assertFalse("/R/x.bin.renamed" in env.provider.items, "the unlink deleted the object at the new key")
    }

}
