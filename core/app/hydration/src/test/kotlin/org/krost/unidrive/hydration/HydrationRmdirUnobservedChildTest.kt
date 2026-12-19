package org.krost.unidrive.hydration

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.engine.MountHost
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * gkrost/universal-drive-core#1385 proposal 2: a live child the folder delete's own listing names, with no row anywhere (the
 * empty item an abandoned upload session left, which no later delta delivers), refused the delete `remote_unobserved` every
 * time: nothing gave the child a row, so the refusal had no end. The refusal stands once, since the client has not seen the
 * child, but the child gets its row as an enumeration would write it: the client's next listing shows it, and the delete
 * after that listing completes.
 */
class HydrationRmdirUnobservedChildTest {
    private class Env {
        val provider = MemProvider()
        val db = StateDatabase(dbPath = TestScratch.directory("ud-1385-db").resolve("state.db"), inMemory = true)
        val engine: MountHost
        val mount: MountEngine

        init {
            db.initialize()
            engine =
                testHost(
                    provider = provider,
                    db = db,
                    syncRoot = TestScratch.directory("ud-1385-sync"),
                    cacheRoot = TestScratch.directory("ud-1385-cache"),
                )
            mount = MountEngine.over(engine)
        }
    }

    @Test
    fun `a folder delete that lists a live child without a row gives the child its row and completes`() = runTest {
        val env = Env()
        env.provider.seedFolder("/R")
        env.mount.enumerateRemoteIntoState(reset = false)
        val hydration = HydrationImpl(env.engine, env.db, recoveryUploadScope = this)
        assertEquals(true, assertIs<ListResult.Ok>(hydration.list("/R")).complete, "precondition: the folder was listed whole")
        // An item no delta delivers: the empty placeholder of an abandoned upload session.
        env.provider.seed("/R/u2.bin", ByteArray(0))

        val refused = assertIs<RmdirResult.NotEmpty>(hydration.rmdir("/R", recursive = true))
        assertEquals(UnobservedChildException.UNOBSERVED, refused.reason)
        assertEquals("/R/u2.bin", refused.child)
        val indexed = assertNotNull(env.db.getEntry("/R/u2.bin"), "the refusal gave the child its row")
        assertEquals("id-/R/u2.bin", indexed.remoteId)

        // The client lists the folder again and sees the child; the delete it then sends completes.
        assertEquals(
            listOf("u2.bin"),
            assertIs<ListResult.Ok>(hydration.list("/R")).entries.map { it.path.substringAfterLast('/') },
        )
        assertEquals(RmdirResult.Ok, hydration.rmdir("/R", recursive = true))
    }

    // The client has not listed the folder since the child got its row: the delete still refuses (gkrost/unidrive-cli#717's
    // window), so a child nobody saw is never deleted by the delete that found it.
    @Test
    fun `a child indexed by a refused folder delete is not deleted before the client lists the folder again`() = runTest {
        val env = Env()
        env.provider.seedFolder("/R")
        env.mount.enumerateRemoteIntoState(reset = false)
        val hydration = HydrationImpl(env.engine, env.db, recoveryUploadScope = this)
        assertEquals(true, assertIs<ListResult.Ok>(hydration.list("/R")).complete, "precondition: the folder was listed whole")
        env.provider.seed("/R/u2.bin", ByteArray(0))

        assertIs<RmdirResult.NotEmpty>(hydration.rmdir("/R", recursive = true))
        val again = assertIs<RmdirResult.NotEmpty>(hydration.rmdir("/R", recursive = true))

        assertEquals("/R/u2.bin", again.child)
        assertNotNull(env.provider.items["/R/u2.bin"], "the child nobody saw is still in the cloud")
    }

    // Review of #1594: the scan keys on the NFC path, so two live ids spelled café and cafe\u0301 are twins of one row. Whichever
    // the listing names first, the delete refuses and neither twin takes the row.
    @Test
    fun `NFC twins in either listing order give neither a row`() = runTest {
        for (order in listOf(listOf(NFC_NAME, NFD_NAME), listOf(NFD_NAME, NFC_NAME))) {
            val env = Env()
            env.provider.seedFolder("/R")
            env.mount.enumerateRemoteIntoState(reset = false)
            val hydration = HydrationImpl(env.engine, env.db, recoveryUploadScope = this)
            assertEquals(true, assertIs<ListResult.Ok>(hydration.list("/R")).complete, "precondition: the folder was listed whole")
            order.forEach { env.provider.seed("/R/$it", ByteArray(0)) }

            assertIs<RmdirResult.NotEmpty>(hydration.rmdir("/R", recursive = true))
            assertNull(env.db.getEntry("/R/$NFC_NAME"), "no twin took the single row (order $order)")
            assertNull(env.db.getEntry("/R/$NFD_NAME"), "no twin took the single row (order $order)")
            assertEquals(2, order.count { env.provider.items.containsKey("/R/$it") }, "both twins are still in the cloud")
        }
    }

    // A decomposed parent is the same folder as its NFC spelling: the child gets its row under the NFC path.
    @Test
    fun `a child of a decomposed parent gets its row under the NFC path`() {
        val env = Env()
        env.provider.seed("/$NFD_NAME/u2.bin", ByteArray(0))
        val child = checkNotNull(env.provider.items["/$NFD_NAME/u2.bin"])
        val folders =
            LiveFolderList(
                db = env.db,
                gather = env.engine.mountWiring.gather,
                guard = env.engine.mountWiring.guard,
                remotePathOf = { path, _ -> path },
                listRemote = { emptyList() },
                log = org.slf4j.LoggerFactory.getLogger(HydrationRmdirUnobservedChildTest::class.java),
            )

        assertEquals(true, folders.indexUnobserved(child, listOf(child)))
        assertNotNull(env.db.getEntry("/$NFC_NAME/u2.bin"), "the child has its row under the NFC path")
    }

    private companion object {
        const val NFC_NAME = "caf\u00e9"
        const val NFD_NAME = "cafe\u0301"
    }
}
