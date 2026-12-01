package org.krost.unidrive.telemetry

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.deleteIfExists
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/** gkrost/unidrive-cli#1181: `telemetry.db` is `history.db` now, renamed in place with its side files, never losing a row. */
class HistoryFileMigrationTest {
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("history-file-migration")
    }

    @AfterTest
    fun tearDown() {
        runCatching { Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { it.deleteIfExists() } } }
    }

    private fun names(): Set<String> = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList().toSet() }

    private fun historyWithOneRow(file: Path, operationId: String) {
        val store = TelemetryStore.open(file)
        try {
            store.upsert(
                listOf(
                    TransferRow(
                        operationId = operationId,
                        profile = "p1",
                        direction = TransferDirection.UPLOAD,
                        path = "/a.bin",
                        queuedAt = 1_700_000_000_000L,
                        result = TransferResult.SUCCESS,
                    ),
                ),
            )
        } finally {
            store.close()
        }
    }

    private fun operationIds(file: Path): List<String> =
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT operation_id FROM transfers").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }

    @Test
    fun `a fresh install creates only the new name`() {
        val file = HistoryFileMigration.resolve(dir)
        assertEquals(dir.resolve("history.db"), file)
        historyWithOneRow(file, "op-1")
        assertTrue("history.db" in names())
        assertFalse(names().any { it.startsWith("telemetry.db") }, "no file of the old name is made: ${names()}")
    }

    @Test
    fun `an old install is renamed once and keeps its rows`() {
        historyWithOneRow(dir.resolve("telemetry.db"), "op-old")

        val file = HistoryFileMigration.resolve(dir)

        assertEquals(dir.resolve("history.db"), file)
        assertFalse(Files.exists(dir.resolve("telemetry.db")), "the old name is gone")
        assertEquals(listOf("op-old"), operationIds(file))
        assertEquals(file, HistoryFileMigration.resolve(dir), "a second start finds nothing left to rename")
        assertEquals(listOf("op-old"), operationIds(file))
    }

    @Test
    fun `the side files move with the database`() {
        Files.write(dir.resolve("telemetry.db"), byteArrayOf(1))
        Files.write(dir.resolve("telemetry.db-wal"), byteArrayOf(2, 2))
        Files.write(dir.resolve("telemetry.db-shm"), byteArrayOf(3, 3, 3))

        HistoryFileMigration.resolve(dir)

        assertEquals(setOf("history.db", "history.db-wal", "history.db-shm"), names())
        assertEquals(2L, Files.size(dir.resolve("history.db-wal")))
        assertEquals(3L, Files.size(dir.resolve("history.db-shm")))
    }

    @Test
    fun `both present keeps the new file and leaves the old one untouched`() {
        Files.write(dir.resolve("telemetry.db"), byteArrayOf(1))
        Files.write(dir.resolve("telemetry.db-wal"), byteArrayOf(2))
        Files.write(dir.resolve("history.db"), byteArrayOf(9, 9))

        val file = HistoryFileMigration.resolve(dir)

        assertEquals(dir.resolve("history.db"), file)
        assertEquals(setOf("history.db", "telemetry.db", "telemetry.db-wal"), names())
        assertEquals(2L, Files.size(dir.resolve("history.db")))
        assertEquals(1L, Files.size(dir.resolve("telemetry.db")))
    }

    @Test
    fun `a failed rename leaves the old file readable and its path is the one opened`() {
        historyWithOneRow(dir.resolve("telemetry.db"), "op-old")
        Files.write(dir.resolve("telemetry.db-wal"), ByteArray(0))

        val file = HistoryFileMigration.resolve(dir) { from, to ->
            if (from.fileName.toString() == "telemetry.db") throw IOException("simulated")
            Files.move(from, to)
        }

        assertEquals(dir.resolve("telemetry.db"), file)
        assertEquals(setOf("telemetry.db", "telemetry.db-wal"), names(), "the side file moved back too")
        assertEquals(listOf("op-old"), operationIds(file))
    }
}
