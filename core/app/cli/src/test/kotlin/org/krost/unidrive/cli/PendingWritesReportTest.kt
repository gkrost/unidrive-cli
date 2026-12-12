package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.krost.unidrive.sync.JdbcStateDatabaseConnector
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.StateDatabaseConnector
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.sync.recordPendingWriteSize
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1198: `status --pending --json` answers, without a daemon, how many writes of a profile never reached the
 * cloud. Every outcome has its own `answer`; only `ok` is `complete`. The report reads state.db read-only and never migrates it.
 */
class PendingWritesReportTest {
    private lateinit var dir: Path
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("pending-writes-report")
        ProfileRemoveHooks.cacheRoot = { dir.resolve("cache") }
        Files.writeString(
            dir.resolve("config.toml"),
            "[general]\ndefault_profile = \"lo\"\n\n[providers.lo]\ntype = \"localfs\"\nmode = \"mount\"\nroot_path = \"/x\"\n",
        )
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        ProfileRemoveHooks.cacheRoot = { SyncEngine.defaultHydrationCacheRoot() }
        dir.toFile().deleteRecursively()
    }

    private val stateDb: Path get() = dir.resolve("lo").resolve("state.db")

    private fun row(
        path: String,
        size: Long,
        remoteId: String?,
    ) = SyncEntry(
        path = path, remoteId = remoteId, remoteHash = null, remoteSize = if (remoteId == null) 0L else size, remoteModified = null,
        localMtime = 1_767_225_600_000L, localSize = size, isFolder = false, isPinned = false, isHydrated = true,
        lastSynced = Instant.now(),
    )

    private fun seed(vararg rows: SyncEntry) {
        Files.createDirectories(stateDb.parent)
        val db = StateDatabase(stateDb)
        try {
            db.initialize()
            rows.forEach { db.upsertEntry(it) }
        } finally {
            db.close()
        }
    }

    private fun report(
        holder: ProfileLockHolder = ProfileLockHolder.NONE,
        connector: StateDatabaseConnector = JdbcStateDatabaseConnector,
    ): JsonObject = PendingWritesReport.read(dir, "lo", holder, connector)

    private fun JsonObject.str(name: String) = getValue(name).jsonPrimitive.content

    private fun JsonObject.flag(name: String) = getValue(name).jsonPrimitive.boolean

    @Test
    fun `a profile with pending uploads counts them and their bytes`() {
        seed(row("/a.bin", 100, null), row("/b.bin", 250, null), row("/cloud.bin", 999, "r1"))

        val r = report()

        assertEquals("ok", r.str("answer"))
        assertTrue(r.flag("complete"))
        assertFalse(r.flag("daemon_running"))
        assertEquals(1, r.getValue("contract_version").jsonPrimitive.int)
        assertEquals("lo", r.str("profile"))
        val uploads = r.getValue("uploads").jsonObject
        assertEquals(2, uploads.getValue("count").jsonPrimitive.int)
        assertEquals(350L, uploads.getValue("bytes").jsonPrimitive.long)
        assertTrue(r.getValue("state_schema").jsonPrimitive.int > 0)
    }

    @Test
    fun `a profile with nothing pending is complete with zero`() {
        seed(row("/cloud.bin", 999, "r1"))

        val r = report()

        assertEquals("ok", r.str("answer"))
        assertTrue(r.flag("complete"))
        assertEquals(0, r.getValue("uploads").jsonObject.getValue("count").jsonPrimitive.int)
    }

    @Test
    fun `a missing database is its own answer and not complete`() {
        val r = report()

        assertEquals("no_database", r.str("answer"))
        assertFalse(r.flag("complete"))
        assertTrue(r.getValue("uploads") is JsonNull)
        assertFalse(Files.exists(stateDb), "the report creates nothing")
    }

    @Test
    fun `a locked database is its own answer and not complete`() {
        seed(row("/a.bin", 1, null))
        val busy =
            object : StateDatabaseConnector by JdbcStateDatabaseConnector {
                override fun openReadOnly(path: Path): Connection = throw SQLException("[SQLITE_BUSY] The database file is locked (database is locked)")
            }

        val r = report(connector = busy)

        assertEquals("locked", r.str("answer"))
        assertFalse(r.flag("complete"))
        assertTrue(r.getValue("uploads") is JsonNull)
    }

    @Test
    fun `a newer schema is its own answer and names the schema`() {
        seed(row("/a.bin", 1, null))
        DriverManager.getConnection("jdbc:sqlite:$stateDb").use { c ->
            c.createStatement().use { it.executeUpdate("UPDATE sync_state SET value='99' WHERE key='schema_version'") }
        }

        val r = report()

        assertEquals("newer_schema", r.str("answer"))
        assertFalse(r.flag("complete"))
        assertEquals(99, r.getValue("state_schema").jsonPrimitive.int)
        assertTrue(r.getValue("uploads") is JsonNull)
    }

    @Test
    fun `a file that is no database is unreadable`() {
        Files.createDirectories(stateDb.parent)
        Files.writeString(stateDb, "this is not a sqlite file, just text padding ".repeat(50))

        val r = report()

        assertEquals("unreadable", r.str("answer"))
        assertFalse(r.flag("complete"))
    }

    @Test
    fun `a running daemon is named and its database is not read`() {
        seed(row("/a.bin", 1, null))

        val r = report(holder = ProfileLockHolder.DAEMON)

        assertEquals("daemon_running", r.str("answer"))
        assertTrue(r.flag("daemon_running"))
        assertFalse(r.flag("complete"))
        assertTrue(r.getValue("uploads") is JsonNull)
    }

    @Test
    fun `another holder of the profile is its own answer`() {
        seed(row("/a.bin", 1, null))

        val r = report(holder = ProfileLockHolder.OTHER)

        assertEquals("profile_in_use", r.str("answer"))
        assertFalse(r.flag("daemon_running"))
        assertFalse(r.flag("complete"))
    }

    @Test
    fun `the report neither writes nor migrates state db`() {
        seed(row("/a.bin", 100, null))
        val before = snapshotOf(stateDb.parent)

        report()

        assertNoWrite(before)
    }

    @Test
    fun `an older readable schema is not migrated`() {
        seed(row("/a.bin", 100, null))
        DriverManager.getConnection("jdbc:sqlite:$stateDb").use { c ->
            c.createStatement().use { it.executeUpdate("UPDATE sync_state SET value='4' WHERE key='schema_version'") }
        }
        val before = snapshotOf(stateDb.parent)

        val r = report()

        assertNoWrite(before)
        assertEquals(4, r.getValue("state_schema").jsonPrimitive.int, "the file's own stamp is reported, not the build's")
    }

    @Test
    fun `status pending json prints the report as one line on stdout`() {
        seed(row("/a.bin", 100, null))
        val out = ByteArrayOutputStream()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))

        val exit = CommandLine(Main()).execute("-c", dir.toString(), "-p", "lo", "status", "--pending", "--json")
        System.setOut(originalOut)

        assertEquals(0, exit)
        val line = out.toString(Charsets.UTF_8).trim()
        assertFalse('\n' in line, line)
        val r = Json.parseToJsonElement(line).jsonObject
        assertEquals("ok", r.str("answer"))
        assertEquals(1, r.getValue("uploads").jsonObject.getValue("count").jsonPrimitive.int)
        assertNull(r["paths"], "no file name leaves the report")
    }

    private fun runCli(vararg args: String): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        val exit = CommandLine(Main()).execute(*args)
        System.setOut(originalOut)
        System.setErr(originalErr)
        return Triple(exit, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    @Test
    fun `status pending json with all is refused and prints nothing on stdout`() {
        seed(row("/a.bin", 100, null))

        val (exit, out, err) = runCli("-c", dir.toString(), "-p", "lo", "status", "--pending", "--json", "--all")

        assertEquals(2, exit, err)
        assertTrue("--all" in err, err)
        assertEquals("", out.trim())
    }

    @Test
    fun `status pending json without -p and without a default profile reports the only profile`() {
        seed(row("/a.bin", 100, null))
        Files.writeString(dir.resolve("config.toml"), "[providers.lo]\ntype = \"localfs\"\nmode = \"mount\"\nroot_path = \"/x\"\n")

        val (exit, out, err) = runCli("-c", dir.toString(), "status", "--pending", "--json")

        assertEquals(0, exit, err)
        val r = Json.parseToJsonElement(out.trim()).jsonObject
        assertEquals("lo", r.str("profile"))
        assertEquals("ok", r.str("answer"))
    }

    // gkrost/unidrive-cli#1452: the human report leaves out a row whose refusal still holds for its bytes. open_write stamps a
    // rewritten never-uploaded row with the size of the new bytes, and the row counts as an upload that waits again.
    @Test
    fun `status pending counts a refused file among the waiting uploads again once its row is stamped for bytes of another size`() {
        Files.createDirectories(stateDb.parent)
        StateDatabase(stateDb).also { db ->
            try {
                db.initialize()
                // What the mount leaves on a never-uploaded file whose upload the provider refused: the failed stamp, and the
                // refusal with the refused bytes' watermark, which a never-uploaded row takes as its baseline.
                db.upsertEntry(row("/a.bin", 9, null))
                db.markUploadFailed("/a.bin", Instant.parse("2026-01-01T00:00:00Z"))
                db.markUploadRefused("/a.bin", "1767225600000|9|1767226200000|blocked by the parent folder's name")
            } finally {
                db.close()
            }
        }
        val refused = runCli("-c", dir.toString(), "-p", "lo", "status", "--pending")
        assertEquals(0, refused.first, refused.third)
        assertTrue("Upload refused: /a.bin — blocked by the parent folder's name" in refused.second, refused.second)

        // The client writes other bytes and closes the file: open_write stamps the row with their size.
        StateDatabase(stateDb).also { db ->
            try {
                db.initialize()
                db.recordPendingWriteSize("/a.bin", 12L)
            } finally {
                db.close()
            }
        }
        val written = runCli("-c", dir.toString(), "-p", "lo", "status", "--pending")
        assertEquals(0, written.first, written.third)
        assertFalse("Upload refused" in written.second, written.second)
        assertTrue("Upload:   1 file(s), 12 B" in written.second, written.second)
    }

    // SQLite opens a WAL database with an empty -wal and a -shm even read-only; state.db itself must be byte- and mtime-identical.
    private fun assertNoWrite(before: Map<String, String>) {
        val after = snapshotOf(stateDb.parent)
        assertEquals(before.getValue("state.db"), after.getValue("state.db"), "state.db is untouched")
        assertEquals(emptySet(), after.keys - before.keys - setOf("state.db-wal", "state.db-shm"), "no file but SQLite's own sidecars appeared")
        assertEquals(0L, Files.size(stateDb.resolveSibling("state.db-wal")).takeIf { Files.exists(stateDb.resolveSibling("state.db-wal")) } ?: 0L, "nothing was logged to the WAL")
    }

    private fun snapshotOf(folder: Path): Map<String, String> =
        Files.list(folder).use { files ->
            files.filter { Files.isRegularFile(it) }.toList().associate {
                it.fileName.toString() to
                    MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(it)).joinToString("") { b -> "%02x".format(b) } +
                    "@" + Files.getLastModifiedTime(it).toMillis()
            }
        }
}
