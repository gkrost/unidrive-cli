package org.krost.unidrive.hydration

import kotlinx.coroutines.runBlocking
import org.krost.unidrive.CloudItem
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.sync.FakeCloudProvider
import org.krost.unidrive.sync.ProgressReporter
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.model.ConflictPolicy
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1087: `Files.createDirectories` on a folder that exists throws and swallows a FileAlreadyExistsException
 * inside the JDK. One named test per call site: no such exception from `createDirectories` when the folder is there, and the
 * folder is still created when it is not.
 */
class CreateDirectoriesGuardTest {
    private lateinit var db: StateDatabase
    private val uploads = TestUploadScope()
    private lateinit var provider: FakeCloudProvider
    private lateinit var engine: SyncEngine

    @BeforeTest
    fun setUp() {
        db = StateDatabase(TestScratch.directory("unidrive-1087-db").resolve("state.db"))
        db.initialize()
        provider = FakeCloudProvider()
        engine = host(provider)
    }

    @AfterTest
    fun tearDown() {
        try {
            uploads.drain()
        } finally {
            db.close()
        }
    }

    private fun host(p: CloudProvider) =
        SyncEngine(
            provider = p,
            db = db,
            syncRoot = TestScratch.directory("unidrive-1087-sync"),
            conflictPolicy = ConflictPolicy.KEEP_BOTH,
            reporter = ProgressReporter.Silent,
            cacheRoot = TestScratch.directory("unidrive-1087-cache"),
        )

    private fun row(
        path: String,
        hydrated: Boolean = false,
        isFolder: Boolean = false,
    ) = SyncEntry(
        path = path,
        remoteId = "id-$path",
        remoteHash = if (isFolder) null else "hash-$path",
        remoteSize = if (isFolder) 0L else 5L,
        remoteModified = Instant.parse("2026-03-28T12:00:00Z"),
        localMtime = null,
        localSize = null,
        isFolder = isFolder,
        isPinned = false,
        isHydrated = hydrated,
        lastSynced = Instant.now(),
    )

    // Only a createDirectories called from this module's own code: the sites of this ticket, not the ones below them
    // (StagedDownload in core still calls it for the staging folder). The ensureDirectory helper's own frames (the lambda,
    // the default-argument bridge) are skipped, so the first frame below them decides: a helper that creates unconditionally
    // is attributed to the hydration caller and turns the tests red.
    private fun calledFromHydration(frames: List<jdk.jfr.consumer.RecordedFrame>): Boolean {
        val at = frames.indexOfFirst { it.method.name == "createDirectories" }
        if (at < 0) return false
        val below = frames.drop(at + 1).map { it.method.type.name }
        return below
            .firstOrNull { !it.startsWith("org.krost.unidrive.io.EnsureDirectoryKt") }
            ?.startsWith("org.krost.unidrive.hydration.") == true
    }

    // The JDK throws (and swallows) FileAlreadyExistsException inside createDirectories; JFR sees every throw.
    private fun createDirectoriesThrows(block: () -> Unit): List<String> {
        jdk.jfr.Recording().use { rec ->
            rec.enable("jdk.JavaExceptionThrow").withStackTrace()
            rec.start()
            block()
            rec.stop()
            val out = Files.createTempFile("jfr-1087", ".jfr")
            try {
                rec.dump(out)
                return jdk.jfr.consumer.RecordingFile.readAllEvents(out)
                    .filter { it.eventType.name == "jdk.JavaExceptionThrow" }
                    .filter { e -> calledFromHydration(e.stackTrace?.frames.orEmpty()) }
                    .mapNotNull { it.getClass("thrownClass")?.name }
            } finally {
                Files.deleteIfExists(out)
            }
        }
    }

    @Test
    fun a_download_into_an_existing_cache_folder_throws_no_file_exception() {
        provider.files["/d/foo.txt"] = "hello".toByteArray()
        db.upsertEntry(row("/d/foo.txt"))
        Files.createDirectories(engine.mount.resolveCachePath("/d/foo.txt").parent)

        val thrown = createDirectoriesThrows { runBlocking { engine.ensureHydrated("/d/foo.txt") } }

        assertEquals(emptyList<String>(), thrown)
    }

    @Test
    fun a_download_into_a_missing_cache_folder_still_creates_it() {
        provider.files["/d/foo.txt"] = "hello".toByteArray()
        db.upsertEntry(row("/d/foo.txt"))
        assertTrue(!Files.exists(engine.mount.resolveCachePath("/d/foo.txt").parent))

        val path = runBlocking { engine.ensureHydrated("/d/foo.txt") }

        assertEquals(5L, Files.size(path))
    }

    /** OneDrive's 412 answer: the bytes landed as a kept-both copy beside the item. */
    private class KeptBothProvider(
        private val inner: FakeCloudProvider,
    ) : CloudProvider by inner {
        override val id = "onedrive"
        override val reportsItemVersions = true

        override suspend fun upload(
            localPath: Path,
            remotePath: String,
            existingRemoteId: String?,
            ifMatchETag: String?,
            onProgress: ((Long, Long) -> Unit)?,
        ): CloudItem =
            CloudItem(
                id = "copy-id",
                name = "doc 1.txt",
                path = remotePath.substringBeforeLast('/') + "/doc 1.txt",
                size = Files.size(localPath),
                isFolder = false,
                modified = Instant.now(),
                created = null,
                hash = "copy-hash",
                mimeType = null,
                version = "\"{C},1\"",
                keptBoth = true,
            )
    }

    private fun stageEdit(cache: Path) {
        db.upsertEntry(row("/d/doc.txt", hydrated = true).copy(remoteVersion = "\"{A},1\""))
        db.markEdited("/d/doc.txt", "\"{A},1\"")
        Files.createDirectories(cache.parent)
        Files.writeString(cache, "edit")
    }

    private fun keptBothUpload(
        mount: MountEngine,
        cache: Path,
    ) {
        runBlocking { mount.uploadMountWriteFromCache("/d/doc.txt", cache, baseToken = "\"{A},1\"") }
    }

    // The copy lands beside the original, so its folder is always the cache copy's own: there is no missing-folder case.
    @Test
    fun adopting_a_kept_both_copy_into_an_existing_folder_throws_no_file_exception() {
        val mount = host(KeptBothProvider(provider)).mount
        val cache = mount.resolveCachePath("/d/doc.txt")

        stageEdit(cache)
        val thrown = createDirectoriesThrows { keptBothUpload(mount, cache) }

        assertEquals(emptyList<String>(), thrown)
        assertEquals("edit", Files.readString(mount.resolveCachePath("/d/doc 1.txt")))
    }

    @Test
    fun a_rename_within_an_existing_cache_folder_throws_no_file_exception() {
        val impl = HydrationImpl(syncEngine = engine, stateDb = db, recoveryUploadScope = uploads.scope)
        db.upsertEntry(row("/a.txt"))
        provider.files["/a.txt"] = "cached".toByteArray()
        val old = engine.mount.resolveCachePath("/a.txt")
        Files.createDirectories(old.parent)
        Files.writeString(old, "cached")

        val thrown = createDirectoriesThrows { runBlocking { impl.rename("/a.txt", "/b.txt") } }

        assertEquals(emptyList<String>(), thrown)
        assertEquals("cached", Files.readString(engine.mount.resolveCachePath("/b.txt")))
    }

    @Test
    fun a_rename_into_a_missing_cache_folder_still_creates_it() {
        val impl = HydrationImpl(syncEngine = engine, stateDb = db, recoveryUploadScope = uploads.scope)
        db.upsertEntry(row("/a.txt"))
        provider.files["/a.txt"] = "cached".toByteArray()
        db.upsertEntry(row("/sub", isFolder = true))
        val old = engine.mount.resolveCachePath("/a.txt")
        Files.createDirectories(old.parent)
        Files.writeString(old, "cached")
        val target = engine.mount.resolveCachePath("/sub/b.txt")
        assertTrue(!Files.exists(target.parent))

        runBlocking { impl.rename("/a.txt", "/sub/b.txt") }

        assertEquals("cached", Files.readString(target))
    }
}
