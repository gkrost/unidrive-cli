package org.krost.unidrive.cli

import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/universal-drive-core#1250: `get` is the mirror hydrate verb, and its downloads are placements:
 * every file `get` places records a `hydration_stats` row of kind `hydrate` in the profile's state.db —
 * one file and every child of a folder. A download that did not happen records nothing. The row's columns
 * are the store's; this pins the verb's call site.
 */
class GetCommandHydrationStatsTest {
    private lateinit var configDir: Path

    @AfterTest
    fun tearDown() {
        configDir.toFile().deleteRecursively()
    }

    private class Run(val exit: Int, val out: String, val err: String)

    /** A mirror localfs profile whose remote holds [children] under `/d`, with rows for them, none hydrated. */
    private fun withProfile(
        children: Map<String, ByteArray>,
        body: (profileDir: Path) -> Unit,
    ) {
        configDir = TestScratch.directory("get-stats")
        val remote = Files.createDirectories(configDir.resolve("remote"))
        val syncRoot = Files.createDirectories(configDir.resolve("local"))
        Files.writeString(
            configDir.resolve("config.toml"),
            """
            [providers.test]
            type = "localfs"
            mode = "mirror"
            sync_root = '${syncRoot.toString().replace('\\', '/')}'
            root_path = '${remote.toString().replace('\\', '/')}'
            """.trimIndent() + "\n",
        )
        val profileDir = Files.createDirectories(configDir.resolve("test"))
        children.forEach { (path, bytes) ->
            Files.createDirectories(remote.resolve(path).parent)
            Files.write(remote.resolve(path), bytes)
        }
        StateDatabase(profileDir.resolve("state.db")).also { db ->
            db.initialize()
            try {
                db.upsertEntry(row("/d", isFolder = true, size = 0))
                children.forEach { (path, bytes) -> db.upsertEntry(row("/$path", isFolder = false, size = bytes.size.toLong())) }
            } finally {
                db.close()
            }
        }
        body(profileDir)
    }

    private fun run(vararg args: String): Run {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        try {
            System.setOut(PrintStream(out, true, Charsets.UTF_8))
            System.setErr(PrintStream(err, true, Charsets.UTF_8))
            val exit = CommandLine(Main()).execute("-c", configDir.toString(), "-p", "test", "get", *args)
            return Run(exit, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
        } finally {
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
    }

    /** The `hydration_stats` row a downloaded path must have gained: kind and count, as the store keeps them. */
    private fun statsRow(profileDir: Path, path: String): Pair<Long, String>? =
        DriverManager.getConnection("jdbc:sqlite:${profileDir.resolve("state.db")}").use { c -> statsRowOf(c, path) }

    private fun statsRowOf(
        c: java.sql.Connection,
        path: String,
    ): Pair<Long, String>? =
        c.prepareStatement("SELECT count, last_type FROM hydration_stats WHERE path = ?").use { stmt ->
            stmt.setString(1, path)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getLong(1) to rs.getString(2)
            }
        }

    private fun row(
        path: String,
        isFolder: Boolean,
        size: Long,
    ) = SyncEntry(
        path = path,
        remoteId = path,
        remoteHash = null,
        remoteSize = size,
        remoteModified = Instant.parse("2026-04-18T12:00:00Z"),
        localMtime = null,
        localSize = null,
        isFolder = isFolder,
        isPinned = false,
        isHydrated = false,
        lastSynced = Instant.parse("2026-04-18T12:00:00Z"),
    )

    @Test
    fun `get on a file records a hydrate placement`() {
        withProfile(mapOf("d/f.bin" to ByteArray(100) { 7 })) { profileDir ->
            val run = run("/d/f.bin")
            assertEquals(0, run.exit, run.out + run.err)
            assertEquals(1L to "hydrate", statsRow(profileDir, "/d/f.bin"), "the verb's download placed the content")
        }
    }

    @Test
    fun `get on a folder records a hydrate placement for every downloaded child`() {
        withProfile(
            mapOf(
                "d/a.bin" to ByteArray(10) { 1 },
                "d/b.bin" to ByteArray(20) { 2 },
            ),
        ) { profileDir ->
            val run = run("/d")
            assertEquals(0, run.exit, run.out + run.err)
            assertEquals(1L to "hydrate", statsRow(profileDir, "/d/a.bin"))
            assertEquals(1L to "hydrate", statsRow(profileDir, "/d/b.bin"))
            assertEquals(null, statsRow(profileDir, "/d"), "the folder itself was never placed")
        }
    }

    @Test
    fun `get on a folder records nothing for a child whose download failed`() {
        withProfile(
            mapOf(
                "d/a.bin" to ByteArray(10) { 1 },
                "d/b.bin" to ByteArray(20) { 2 },
                "d/gone.bin" to ByteArray(30) { 3 },
            ),
        ) { profileDir ->
            // The row says the child exists, the provider no longer has it: that download fails and is skipped.
            Files.delete(configDir.resolve("remote/d/gone.bin"))
            val run = run("/d")
            assertEquals(GetCommand.SKIPPED_EXIT, run.exit, run.out + run.err)
            assertTrue(run.out.contains("skipped"), run.out)
            assertEquals(1L to "hydrate", statsRow(profileDir, "/d/a.bin"), "the downloaded child recorded")
            assertEquals(1L to "hydrate", statsRow(profileDir, "/d/b.bin"), "the downloaded child recorded")
            assertEquals(null, statsRow(profileDir, "/d/gone.bin"), "a download that did not happen records nothing")
        }
    }

    @Test
    fun `get of a path with no sync_entries row records no placement`() {
        // The store's stale-row contract ties a hydration_stats row to an alive sync_entries row
        // (the tombstone purge drops the orphans): the verb writes no row the purge would delete.
        withProfile(emptyMap()) { profileDir ->
            Files.write(configDir.resolve("remote/untracked.bin"), ByteArray(100) { 7 })
            val run = run("/untracked.bin")
            assertEquals(0, run.exit, run.out + run.err)
            assertTrue(run.out.contains("Downloaded"), run.out)
            assertTrue(Files.exists(configDir.resolve("local/untracked.bin")), "the file was downloaded")
            assertEquals(null, statsRow(profileDir, "/untracked.bin"), "no row without its sync_entries counterpart")
        }
    }
}
