package org.krost.unidrive.tracking

import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/**
 * gkrost/unidrive-cli#507: on a provider with write tokens of its own (OneDrive's eTag), a replace and a delete carry the
 * version the scan saw, so a version saved in the cloud after the scan is refused instead of overwritten. The fake refuses
 * a write whose token is not the item's current version, as Graph answers 412.
 */
class TrackingEngineVersionGuardTest {
    private lateinit var workDir: Path
    private lateinit var syncRoot: Path
    private lateinit var dbPath: Path
    private lateinit var provider: FakeTrackingProvider

    private val v1 = "v1".toByteArray()
    private val localEdit = "local edit".toByteArray()
    private val colleague = "colleague edit".toByteArray()

    @BeforeTest
    fun setUp() {
        workDir = TestScratch.directory("tracking-version-guard")
        syncRoot = workDir.resolve("sync-root").also { Files.createDirectories(it) }
        dbPath = workDir.resolve("tracking.db")
        provider = FakeTrackingProvider().apply { reportsItemVersions = true }
    }

    @AfterTest
    fun tearDown() {
        workDir.toFile().deleteRecursively()
    }

    private fun engine(tracking: TrackingSet) = TrackingEngine(provider, tracking, syncRoot)

    private fun withSyncedReport(body: (SqliteTrackingSet) -> Unit) {
        provider.files["/report.txt"] = v1
        val tracking = SqliteTrackingSet(dbPath).also { it.initialize() }
        try {
            engine(tracking).syncOnce()
            assertEquals(provider.versionOf("/report.txt", v1), tracking.lookup("/report.txt")?.remoteVersion, "the scan-time version is kept")
            body(tracking)
        } finally {
            tracking.close()
        }
    }

    @Test
    fun `a replace carries the scan-time version as its guard`() =
        withSyncedReport { tracking ->
            Files.write(syncRoot.resolve("report.txt"), localEdit)

            val report = engine(tracking).syncOnce()

            assertEquals(ApplyOutcome.SUCCESS, report.applied.single().outcome, "${report.applied}")
            assertEquals(listOf("/report.txt" to provider.versionOf("/report.txt", v1)), provider.uploadIfMatches)
            assertContentEquals(localEdit, provider.files["/report.txt"])
            assertEquals(provider.versionOf("/report.txt", localEdit), tracking.lookup("/report.txt")?.remoteVersion, "the upload's version")
        }

    @Test
    fun `a remote edit saved between the scan and the replace is refused, not overwritten`() =
        withSyncedReport { tracking ->
            val before = tracking.lookup("/report.txt")!!
            Files.write(syncRoot.resolve("report.txt"), localEdit)
            provider.afterDelta = { provider.files["/report.txt"] = colleague }

            val report = engine(tracking).syncOnce()

            assertEquals(ApplyOutcome.SKIPPED, report.applied.single().outcome, "${report.applied}")
            assertContentEquals(colleague, provider.files["/report.txt"], "the colleague's version must survive")
            assertEquals(before, tracking.lookup("/report.txt")?.copy(lastSynced = before.lastSynced), "the row is restored")
            assertContentEquals(localEdit, Files.readAllBytes(syncRoot.resolve("report.txt")))
        }

    @Test
    fun `a refused replace the provider keeps both of leaves the newer version at the path and the edit beside it`() =
        withSyncedReport { tracking ->
            provider.keepBothOnRefusal = true
            Files.write(syncRoot.resolve("report.txt"), localEdit)
            provider.afterDelta = { provider.files["/report.txt"] = colleague }

            val report = engine(tracking).syncOnce()

            assertEquals(ApplyOutcome.SUCCESS, report.applied.single().outcome, "${report.applied}")
            assertContentEquals(colleague, provider.files["/report.txt"], "the colleague's version must survive")
            assertContentEquals(localEdit, provider.files["/report 1.txt"], "the edit landed beside it")
            assertEquals(provider.versionOf("/report.txt", v1), tracking.lookup("/report.txt")?.remoteVersion, "the copy is not this row's")

            val next = engine(tracking).syncOnce()
            assertTrue(next.plan.none { it is ReconcileAction.UploadLocal }, "nothing is sent again: ${next.plan}")
            assertContentEquals(colleague, Files.readAllBytes(syncRoot.resolve("report.txt")), "the newer version takes the path")
            assertContentEquals(localEdit, Files.readAllBytes(syncRoot.resolve("report 1.txt")), "the edit is the copy here too")
            assertContentEquals(colleague, provider.files["/report.txt"])
        }

    @Test
    fun `a version moved without a content change guards the replace once the scan saw it`() =
        withSyncedReport { tracking ->
            provider.versions["/report.txt"] = "etag-metadata-change"
            Files.write(syncRoot.resolve("report.txt"), localEdit)

            val report = engine(tracking).syncOnce()

            assertEquals(ApplyOutcome.SUCCESS, report.applied.single().outcome, "${report.applied}")
            assertEquals(listOf<Pair<String, String?>>("/report.txt" to "etag-metadata-change"), provider.uploadIfMatches)
            assertContentEquals(localEdit, provider.files["/report.txt"])
        }

    @Test
    fun `the scan-time version is kept for a pass whose delta does not list the item`() =
        withSyncedReport { tracking ->
            provider.incrementalAware = true
            provider.versions["/report.txt"] = "etag-metadata-change"
            provider.incrementalChanges["/report.txt"] = v1
            engine(tracking).syncOnce() // the delta lists the metadata change
            provider.incrementalChanges.clear()
            Files.write(syncRoot.resolve("report.txt"), localEdit)

            val report = engine(tracking).syncOnce() // lists nothing: the row is the scan's view

            assertEquals(ApplyOutcome.SUCCESS, report.applied.single().outcome, "${report.applied}")
            assertEquals(listOf<Pair<String, String?>>("/report.txt" to "etag-metadata-change"), provider.uploadIfMatches)
        }

    @Test
    fun `a local delete is refused when the remote changes after the scan`() =
        withSyncedReport { tracking ->
            Files.delete(syncRoot.resolve("report.txt"))
            provider.afterDelta = { provider.files["/report.txt"] = colleague }

            val permissive = BatchGuard(maxDeleteRatio = 1.0, maxDeleteAbsolute = Int.MAX_VALUE)
            val report = TrackingEngine(provider, tracking, syncRoot, batchGuard = permissive).syncOnce()

            assertEquals(ApplyOutcome.SKIPPED, report.applied.single().outcome, "a refused delete is a collision: ${report.applied}")
            assertEquals(listOf("/report.txt" to provider.versionOf("/report.txt", v1)), provider.deleteIfMatches)
            assertContentEquals(colleague, provider.files["/report.txt"], "the colleague's version must survive")
            assertEquals(TrackState.TrackedSynced, tracking.lookup("/report.txt")?.state, "the row stays for collision review")
        }

    @Test
    fun `a row from before the version column replaces unguarded as before`() {
        provider.incrementalAware = true
        provider.files["/report.txt"] = v1
        SqliteTrackingSet(dbPath).let { engine(it.also { t -> t.initialize() }).syncOnce(); it.close() }
        // The db of an older build: no remote_version column (and no trigger that names it).
        DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath().toUri()}").use { c ->
            c.createStatement().use { st ->
                st.executeUpdate("DROP TRIGGER tracking_remote_version_follows_etag")
                st.executeUpdate("ALTER TABLE tracking_entries DROP COLUMN remote_version")
            }
        }
        val tracking = SqliteTrackingSet(dbPath).also { it.initialize() }
        try {
            val row = assertNotNull(tracking.lookup("/report.txt"), "the row survives the migration")
            assertNull(row.remoteVersion)
            Files.write(syncRoot.resolve("report.txt"), localEdit)

            val report = engine(tracking).syncOnce() // incremental, lists nothing: no scan-time version is known

            assertEquals(ApplyOutcome.SUCCESS, report.applied.single().outcome, "${report.applied}")
            assertEquals(listOf<Pair<String, String?>>("/report.txt" to null), provider.uploadIfMatches, "no token it does not have")
            assertContentEquals(localEdit, provider.files["/report.txt"])
            assertEquals(provider.versionOf("/report.txt", localEdit), tracking.lookup("/report.txt")?.remoteVersion, "and it has one now")
        } finally {
            tracking.close()
        }
    }
}
