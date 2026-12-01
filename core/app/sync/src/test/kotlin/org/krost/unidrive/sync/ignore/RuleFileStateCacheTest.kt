package org.krost.unidrive.sync.ignore

import org.krost.unidrive.sync.RuleFileRow
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.sync.ruleFileRow
import org.krost.unidrive.sync.ruleFileRows
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1167: the mount's ignore probe asked state.db about every rule file above every path, again at every
 * scan. These tests count those reads, and pin that a rule file that appears, changes or goes away still takes effect.
 */
class RuleFileStateCacheTest {
    private val cacheDir: Path = TestScratch.directory("unidrive-1167-cache")
    private var now = 1_000_000L

    /** state.db as the probe sees it: the rows of rule files, and how many times it was asked. */
    private class FakeState {
        val rows = HashMap<String, RuleFileRow>()
        var reads = 0
    }

    private val state = FakeState()

    private fun ignore(): UploadIgnore = UploadIgnore(source(), IgnoreSettings(), revalidateAfterMs = 5_000, clock = { now })

    private fun source(): CacheIgnoreSource {
        val rows =
            RuleFileRows(
                listOf(IgnoreTree.UNIDRIVE_FILE, IgnoreTree.GIT_FILE),
                load = { state.reads++; state.rows },
                live = { path -> state.reads++; state.rows[path] },
            )
        return CacheIgnoreSource(cacheDir, rows = rows, lost = rows::lost, inCloud = rows::inCloud)
    }

    private fun writeRuleFile(
        dir: String,
        text: String,
    ) {
        val d = cacheDir.resolve(dir.trim('/'))
        Files.createDirectories(d)
        Files.writeString(d.resolve(".unidrive.ignore"), text)
    }

    private fun deleteRuleFile(dir: String) = Files.delete(cacheDir.resolve(dir.trim('/')).resolve(".unidrive.ignore"))

    @Test
    fun `reads of state per upload are a small constant for repeated uploads in the same folders`() {
        val u = ignore()
        val deep = (1..17).joinToString("/", prefix = "/") { "d$it" }
        val folders = (1..8).map { "$deep/f$it" }
        val rounds = 50
        var uploads = 0
        repeat(rounds) {
            now += 6_000
            u.generation()
            for (f in folders) {
                for (n in 1..3) {
                    assertFalse(u.isIgnored("$f/file$n.bin", false))
                    uploads++
                }
            }
        }
        // One batched read per scan, none per upload: far below the 34 reads per upload the issue measured.
        assertTrue(state.reads <= rounds + 1, "state reads ${state.reads} for $uploads uploads in $rounds scans")
    }

    @Test
    fun `a rule file written through the mount excludes the next upload without a new scan`() {
        val u = ignore()
        assertFalse(u.isIgnored("/proj/a.log", false))
        writeRuleFile("proj", "*.log\n")
        state.rows["/proj/.unidrive.ignore"] = RuleFileRow(inCloud = false, lost = true)
        u.ruleFileWritten("/proj/.unidrive.ignore")
        assertTrue(u.isIgnored("/proj/a.log", false))
    }

    @Test
    fun `a row a sync pass wrote for a lost rule file holds its folder back at the next scan`() {
        val u = ignore()
        assertFalse(u.isIgnored("/proj/a.bin", false))
        state.rows["/proj/.unidrive.ignore"] = RuleFileRow(inCloud = false, lost = true)
        now += 6_000
        assertTrue(u.isIgnored("/proj/a.bin", false), "the row is seen at the next scan")
    }

    @Test
    fun `a deleted rule file stops excluding`() {
        writeRuleFile("proj", "*.log\n")
        val u = ignore()
        assertTrue(u.isIgnored("/proj/a.log", false))
        deleteRuleFile("proj")
        u.ruleFileWritten("/proj/.unidrive.ignore")
        assertFalse(u.isIgnored("/proj/a.log", false), "deleted through the mount")

        writeRuleFile("proj", "*.log\n")
        u.ruleFileWritten("/proj/.unidrive.ignore")
        assertTrue(u.isIgnored("/proj/a.log", false))
        deleteRuleFile("proj")
        now += 6_000
        assertFalse(u.isIgnored("/proj/a.log", false), "deleted behind the engine's back, seen at the next scan")
    }

    @Test
    fun `a changed rule file applies its new rules`() {
        writeRuleFile("proj", "*.log\n")
        val u = ignore()
        assertTrue(u.isIgnored("/proj/a.log", false))
        assertFalse(u.isIgnored("/proj/b.out", false))
        writeRuleFile("proj", "*.out\n")
        u.ruleFileWritten("/proj/.unidrive.ignore")
        assertFalse(u.isIgnored("/proj/a.log", false))
        assertTrue(u.isIgnored("/proj/b.out", false))
        writeRuleFile("proj", "*.log\n*.out\n")
        now += 6_000
        assertTrue(u.isIgnored("/proj/a.log", false), "changed behind the engine's back, seen at the next scan")
        assertTrue(u.isIgnored("/proj/b.out", false))
    }
}

/** gkrost/unidrive-cli#1167 review: a snapshot a scan start overtook after its last check is not served to the next reader. */
class RuleFileRowsPublishRaceTest {
    private val path = "/a/.unidrive.ignore"
    private val stale = RuleFileRow(inCloud = true, lost = false)
    private val fresh = RuleFileRow(inCloud = false, lost = true)

    @Test
    fun `a scan start between the last check and the publish does not leave the old rows to the next reader`() {
        var state = mapOf(path to stale)
        var loads = 0
        lateinit var rows: RuleFileRows
        var raced = false
        rows =
            RuleFileRows(
                listOf(IgnoreTree.UNIDRIVE_FILE),
                load = { loads++; state },
                live = { state[it] },
                beforePublish = {
                    if (!raced) {
                        raced = true
                        state = mapOf(path to fresh)
                        rows.newScan()
                    }
                },
            )
        rows.row(path) // the racing reader: its read is overtaken by the scan start
        assertEquals(fresh, rows.row(path), "the next reader, in the new scan, must not get the old map")
        assertEquals(2, loads, "the new scan read the rows again")
    }
}

/** The one batched read answers like the read of each row on its own. */
class RuleFileRowsQueryTest {
    private val db = StateDatabase(TestScratch.directory("unidrive-1167-db").resolve("state.db")).also { it.initialize() }

    @AfterTest
    fun close() = db.close()

    private fun row(
        path: String,
        remoteId: String?,
        hydrated: Boolean = false,
        folder: Boolean = false,
    ) = SyncEntry(
        path = path, remoteId = remoteId, remoteHash = null, remoteSize = 0L, remoteModified = null,
        localMtime = 1L, localSize = 1L, isFolder = folder, isPinned = false, isHydrated = hydrated, lastSynced = Instant.now(),
    )

    @Test
    fun `the batched read of rule file rows equals the single read of each row`() {
        db.upsertEntry(row("/a/.unidrive.ignore", "r1"))
        db.upsertEntry(row("/b/c/.gitignore", null, hydrated = true))
        db.upsertEntry(row("/d/.gitignore", null, hydrated = false))
        db.upsertEntry(row("/e/.gitignore", "r2", folder = true))
        db.upsertEntry(row("/f/notes.txt", "r3"))
        val all = db.ruleFileRows(listOf(".unidrive.ignore", ".gitignore"))

        assertEquals(setOf("/a/.unidrive.ignore", "/b/c/.gitignore", "/d/.gitignore"), all.keys)
        for (path in listOf("/a/.unidrive.ignore", "/b/c/.gitignore", "/d/.gitignore", "/e/.gitignore", "/none/.gitignore")) {
            assertEquals(db.ruleFileRow(path), all[path], path)
        }
        assertEquals(RuleFileRow(inCloud = true, lost = false), all["/a/.unidrive.ignore"])
        assertEquals(RuleFileRow(inCloud = false, lost = true), all["/b/c/.gitignore"])
        assertEquals(RuleFileRow(inCloud = false, lost = false), all["/d/.gitignore"])
    }
}
