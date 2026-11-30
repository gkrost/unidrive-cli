package org.krost.unidrive.sync

import org.krost.unidrive.sync.model.EntryStatus
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#607: the dead/live gauge of state.db, one read over real database files in a scratch folder. */
class DeadLiveGaugeTest {
    private lateinit var dir: Path
    private lateinit var dbFile: Path
    private lateinit var db: StateDatabase

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("unidrive-dead-live-gauge")
        dbFile = dir.resolve("state.db")
        db = StateDatabase(dbFile).also { it.initialize() }
    }

    @AfterTest
    fun tearDown() {
        db.close()
        dir.toFile().deleteRecursively()
    }

    private fun put(
        path: String,
        status: EntryStatus,
    ) = db.upsertEntry(
        SyncEntry(
            path = path,
            remoteId = "id-$path",
            remoteHash = "h",
            remoteSize = 1,
            remoteModified = Instant.parse("2026-11-01T00:00:00Z"),
            localMtime = 1,
            localSize = 1,
            isFolder = false,
            isPinned = false,
            isHydrated = false,
            lastSynced = Instant.parse("2026-11-01T00:00:00Z"),
            status = status,
        ),
    )

    @Test
    fun `the gauge counts the live rows and the tombstones apart and gives the ratio`() {
        repeat(3) { put("/live-$it", EntryStatus.EXISTS) }
        repeat(5) { put("/dead-$it", EntryStatus.DELETED) }
        put("/trashed", EntryStatus.TRASHED)

        val gauge = db.deadLiveGauge()

        assertEquals(DeadLiveGauge(live = 3, dead = 5), gauge)
        assertEquals(5.0 / 3, gauge.deadPerLive)
        assertEquals(0.625, gauge.deadShare)
        assertEquals("""{"live":3,"dead":5}""", gauge.statusJson())
        assertTrue("3 live, 5 dead" in gauge.summary() && "1.67 dead per live row" in gauge.summary(), gauge.summary())
    }

    @Test
    fun `an empty state reads 0 live 0 dead with no ratio and no division error`() {
        val gauge = db.deadLiveGauge()

        assertEquals(DeadLiveGauge(0, 0), gauge)
        assertNull(gauge.deadPerLive)
        assertEquals(0.0, gauge.deadShare)
        assertEquals("""{"live":0,"dead":0}""", gauge.statusJson())
        assertTrue("0 live, 0 dead" in gauge.summary() && "per live" !in gauge.summary(), gauge.summary())
    }

    @Test
    fun `only tombstones leave the ratio undefined, not infinite`() {
        repeat(2) { put("/dead-$it", EntryStatus.DELETED) }

        val gauge = db.deadLiveGauge()

        assertEquals(DeadLiveGauge(live = 0, dead = 2), gauge)
        assertNull(gauge.deadPerLive)
        assertEquals(1.0, gauge.deadShare)
    }

    @Test
    fun `reading the gauge writes nothing to state_db or its journal`() {
        repeat(3) { put("/live-$it", EntryStatus.EXISTS) }
        repeat(5) { put("/dead-$it", EntryStatus.DELETED) }
        db.close()
        db = StateDatabase(dbFile).also { it.initialize() }
        fun bytes(): List<ByteArray> =
            listOf("state.db", "state.db-wal").map { name -> dir.resolve(name).let { if (Files.exists(it)) Files.readAllBytes(it) else ByteArray(0) } }
        val before = bytes()

        db.deadLiveGauge()
        db.deadLiveStatusJson()

        before.zip(bytes()).forEach { (b, a) -> assertContentEquals(b, a) }
        db.close()
        val readOnly = StateDatabase(dbFile, readOnly = true).also { it.initialize() }
        val fileBefore = Files.readAllBytes(dbFile)
        try {
            assertEquals(DeadLiveGauge(3, 5), readOnly.deadLiveGauge())
        } finally {
            readOnly.close()
        }
        assertContentEquals(fileBefore, Files.readAllBytes(dbFile))
    }
}
