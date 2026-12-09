package org.krost.unidrive.sync

import kotlinx.coroutines.test.runTest
import org.krost.unidrive.CaseSensitivity
import org.krost.unidrive.engine.BackupsNamespace
import org.krost.unidrive.engine.EngineCoreHost
import org.krost.unidrive.engine.TrashNamespace
import org.krost.unidrive.engine.ViewNamespaces
import org.krost.unidrive.sync.ignore.IgnoreSettings
import org.krost.unidrive.testing.TestScratch
import org.krost.unidrive.sync.model.EntryStatus
import org.krost.unidrive.sync.model.SyncEntry
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * #265 E2: the shared core of the profile (guard, gather, enumeration, cache layout, ignore rules) is built by
 * [EngineCoreHost] in :app:engine-core; [SyncEngine] uses one instead of building its own. These tests pin the
 * invariants of the extraction:
 *  - the engine and a bare host, given the same arguments, build the same wiring;
 *  - a host refreshes the trash and backups namespaces from state.db, with no pass run;
 *  - the mirror engine keeps its own two `init` lines (the placeholder guard and the kept-aside hook).
 * The mount-operations invariant (`mount operations run on a bare host`) runs in :app:hydration, where
 * `MountEngine` lives (the test edge `:app:sync -> :app:hydration` is forbidden).
 */
class EngineCoreHostWiringTest {
    private lateinit var base: Path
    private lateinit var db: StateDatabase
    private lateinit var provider: FakeCloudProvider

    @BeforeTest
    fun setUp() {
        base = TestScratch.directory("ud-265-e2-wiring")
        db = StateDatabase(base.resolve("state.db")).also { it.initialize() }
        provider = FakeCloudProvider()
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    // The profile's shared arguments: everything below hands the SAME map of them to both builders.
    private val configuredExcludes = listOf("/keepLocal/**")
    private val scope = listOf("/Documents")
    private val ignoreSettings = IgnoreSettings(accountRules = listOf("build/"))
    private val tracker = EnumerationTracker()
    private val uploadInFlight: (String) -> Boolean = { false }
    private val trash = TrashNamespace()
    private val backups = BackupsNamespace()
    private val views = ViewNamespaces.NONE

    private fun syncRoot(): Path = Files.createDirectories(base.resolve("root"))

    private fun cacheRoot(): Path = base.resolve("cache")

    private fun engine(folds: Boolean) =
        SyncEngine(
            provider = provider,
            db = db,
            syncRoot = syncRoot(),
            excludePatterns = configuredExcludes,
            syncPaths = scope,
            standingScope = scope,
            verifyIntegrity = true,
            providerId = "test",
            maxConcurrentTransfersOverride = 2,
            cacheRoot = cacheRoot(),
            cacheKey = "profile",
            mountIgnore = ignoreSettings,
            trashNamespace = trash,
            viewNamespaces = views,
            backupsNamespace = backups,
            enumerationTracker = tracker,
            uploadInFlight = uploadInFlight,
            localFoldsCase = folds,
            reporter = ProgressReporter.Silent,
        )

    private fun bareHost(folds: Boolean) =
        EngineCoreHost(
            provider = provider,
            db = db,
            excludePatterns = configuredExcludes,
            syncPaths = scope,
            standingScope = scope,
            verifyIntegrity = true,
            providerId = "test",
            maxConcurrentTransfersOverride = 2,
            cacheRoot = cacheRoot(),
            cacheKey = "profile",
            mountIgnore = ignoreSettings,
            trashNamespace = trash,
            viewNamespaces = views,
            backupsNamespace = backups,
            enumerationTracker = tracker,
            uploadInFlight = uploadInFlight,
            localRoot = syncRoot(),
            localFoldsCase = folds,
            matchesGlob = Reconciler::matchesGlob,
            acceptExcludePatterns = ExcludePatterns::accepted,
        )

    @Test
    fun `the engine and a bare host build the same wiring`() =
        runTest {
            val engine = engine(folds = false)
            val bare = bareHost(folds = false)

            for (wiring in listOf(engine.mountWiring, bare.mountWiring)) {
                // The guard budgets: the profile's transfer override narrows the budget on both (the
                // provider's metadata is unknown for "test", so the conservative cap is 4).
                assertEquals(2, wiring.guard.maxConcurrentTransfers, "transfer budget")
                assertEquals(4, wiring.guard.maxConcurrentSmallDownloads, "small-download budget")
                assertEquals(4, wiring.guard.maxConcurrentLargeDownloads, "large-download budget")
                // The tracked scope: the standing scope and the per-run paths, normalised the same way.
                assertEquals(bare.mountWiring.guard.trackScope, wiring.guard.trackScope)
                // The exclude patterns: with the ignore rules on, the built-in defaults are theirs
                // (overridable), the profile's own stay plain patterns.
                assertNull(wiring.guard.matchingExcludePattern("/x/Thumbs.db"), "the built-in defaults are the ignore rules' now")
                assertTrue(wiring.guard.isExcludedPath("/keepLocal/file.txt"), "the profile's own pattern stays")
                assertTrue(wiring.guard.isExcludedPath("/Documents/site/build", isDir = true), "the ignore rules' account rule")
                assertFalse(wiring.guard.isExcludedPath("/Documents/keep.txt"))
                // The wiring options: the per-run paths, the integrity flag and the local root.
                assertEquals(bare.mountWiring.options, wiring.options)
            }
            // The cache layout agrees: same cache root and key, same file for the same logical path.
            assertEquals(bare.mountWiring.cachePathOf("/a/b.txt"), engine.mountWiring.cachePathOf("/a/b.txt"))
            // The ignore rules are present on both (and absent without mountIgnore).
            assertNotNull(engine.uploadIgnore, "the engine's upload ignore rules")
            assertNotNull(bare.uploadIgnore, "the bare host's upload ignore rules")
            assertNull(
                EngineCoreHost(
                    provider = provider,
                    db = db,
                    matchesGlob = { _, _ -> false },
                    acceptExcludePatterns = { it },
                ).uploadIgnore,
                "a host without ignore settings builds none",
            )
            // The case policy agrees: the provider folds case (fake default), so both fold.
            assertEquals(bareHost(folds = false).caseFolds, engine(folds = false).caseFolds)
            // ... and a case-sensitive provider with a case-sensitive root folds nowhere.
            provider.caseSensitivity = CaseSensitivity.SENSITIVE
            assertFalse(bareHost(folds = false).caseFolds, "sensitive provider, folding root: no fold")
            assertFalse(engine(folds = false).caseFolds, "the engine folds by the same rule")
            provider.caseSensitivity = CaseSensitivity.INSENSITIVE_PRESERVING

            // The injected instances are the ones both wirings use: the host never builds its own
            // (the daemon hands the same namespaces to the engine and the read-only provider).
            assertSame(trash, engine.mountWiring.guard.trash)
            assertSame(backups, engine.mountWiring.guard.backups)
            assertSame(views, engine.mountWiring.guard.views)
            assertSame(tracker, engine.mountWiring.enumeration.tracker)
            assertSame(uploadInFlight, engine.mountWiring.uploadInFlight)
            assertSame(trash, bare.mountWiring.guard.trash)
            assertSame(backups, bare.mountWiring.guard.backups)
            assertSame(tracker, bare.mountWiring.enumeration.tracker)
            assertSame(uploadInFlight, bare.mountWiring.uploadInFlight)
        }

    @Test
    fun `a host refreshes the trash and backups namespaces`() {
        db.upsertEntry(folderRow("/Papierkorb", TrashNamespace.ROOT_ID))
        db.upsertEntry(folderRow("/Backups", BackupsNamespace.ROOT_ID))
        val hostTrash = TrashNamespace()
        val hostBackups = BackupsNamespace()

        val host =
            EngineCoreHost(
                provider = provider,
                db = db,
                trashNamespace = hostTrash,
                backupsNamespace = hostBackups,
                matchesGlob = { _, _ -> false },
                acceptExcludePatterns = { it },
            )

        // Roots known from state rows, with no pass run.
        assertEquals("/Papierkorb", hostTrash.rootPath())
        assertEquals("/Backups", hostBackups.rootPath())
        assertTrue(host.guard.isReadOnlyPath("/Papierkorb/old.txt"), "the refreshed trash root is read-only")
        assertTrue(host.guard.isReadOnlyPath("/Backups/device"), "the refreshed backups root is read-only")
    }

    @Test
    fun `a mirror engine still sets its placeholder guard`() {
        val root = Files.createDirectories(base.resolve("mirror-root"))
        val placeholder = PlaceholderManager(root)
        val engine =
            SyncEngine(
                provider = provider,
                db = db,
                syncRoot = root,
                placeholder = placeholder,
                reporter = ProgressReporter.Silent,
            )

        // The two mirror-only init lines: the file-in-the-way guard proves cloud bytes...
        val bytes = "the cloud's copy".toByteArray()
        val file = Files.createDirectories(root.resolve("dir")).resolve("file.txt")
        Files.write(file, bytes)
        Files.setLastModifiedTime(file, FileTime.fromMillis(1_000))
        db.upsertEntry(
            SyncEntry(
                path = "/dir/file.txt",
                remoteId = "id-1",
                remoteHash = "h",
                remoteSize = bytes.size.toLong(),
                remoteModified = Instant.parse("2026-03-28T12:00:00Z"),
                localMtime = 1_000,
                localSize = bytes.size.toLong(),
                isFolder = false,
                isPinned = false,
                isHydrated = true,
                lastSynced = Instant.now(),
                status = EntryStatus.EXISTS,
                localHash = HashVerifier.computeSha256Hex(file),
            ),
        )
        assertTrue(
            placeholder.fileInTheWayGuard.bytesProvablyInCloud("/dir/file.txt", file),
            "the engine's placeholder guard proves the cloud copy (the built-in default answers false)",
        )
        // ... and the kept-aside hook is wired (the default is null).
        assertNotNull(placeholder.onFileKeptAside, "the kept-aside hook of the mirror engine")
    }

    @Test
    fun `a mirror profiles guard is built on the mirror ignore rules`() {
        val root = Files.createDirectories(base.resolve("mirror-rules-root"))
        val engine =
            SyncEngine(
                provider = provider,
                db = db,
                syncRoot = root,
                mirrorIgnore = IgnoreSettings(accountRules = listOf("**/*.tmp", "!keep.tmp")),
                reporter = ProgressReporter.Silent,
            )
        val guard = engine.mountWiring.guard

        // The built-in defaults are the rules' now: no default pattern answers as the guard's own.
        assertNull(guard.matchingExcludePattern("/x/Thumbs.db"), "the defaults are the mirror ignore rules'")

        // The rules decide: an account rule matches, its `!`-override lifts the match, so the guard
        // answers exactly what the upload path's rules answer.
        assertTrue(guard.isExcludedPath("/other.tmp"), "the rule matches")
        assertFalse(guard.isExcludedPath("/keep.tmp"), "the `!`-override lifts the rule")
    }

    // #1323 row 2: the profile's large-download cap narrows the audited budget and never widens it.
    @Test
    fun `the large-download cap narrows the audited budget and never widens it`() {
        fun host(override: Int?) =
            EngineCoreHost(
                provider = provider,
                db = db,
                providerId = "test",
                cacheRoot = cacheRoot(),
                cacheKey = "profile",
                localRoot = syncRoot(),
                matchesGlob = Reconciler::matchesGlob,
                acceptExcludePatterns = ExcludePatterns::accepted,
                maxConcurrentLargeDownloadsOverride = override,
            )

        assertEquals(2, host(2).guard.maxConcurrentLargeDownloads, "the override narrows the audited cap")
        assertEquals(4, host(99).guard.maxConcurrentLargeDownloads, "an override above the audit clamps to it")
        assertEquals(4, host(null).guard.maxConcurrentLargeDownloads, "absent = the audited cap")
    }

    private fun folderRow(
        path: String,
        remoteId: String,
    ) = SyncEntry(
        path = path,
        remoteId = remoteId,
        remoteHash = null,
        remoteSize = 0L,
        remoteModified = Instant.parse("2026-03-28T12:00:00Z"),
        localMtime = null,
        localSize = null,
        isFolder = true,
        isPinned = false,
        isHydrated = false,
        lastSynced = Instant.now(),
    )
}
