package org.krost.unidrive.internxt

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.auth.AtRestProtection
import org.krost.unidrive.auth.CredentialProtector
import org.krost.unidrive.io.defaultTokenPath
import org.krost.unidrive.sync.ProgressReporter
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.model.ConflictPolicy
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.krost.unidrive.testing.TestScratch

/**
 * Live smoke set for Internxt that closes the delete, delta-change and sync round-trip gaps of the
 * 5+5+2 target. Runs only against the `internxt_test` profile (override with
 * UNIDRIVE_LIVE_INTERNXT_PROFILE), never the primary account, and every test works inside its own
 * throwaway remote folder that it removes again.
 *
 * Gated: UNIDRIVE_INTEGRATION_TESTS=true plus the profile's credentials.json. Without them each
 * test reports as skipped (not as a silent pass).
 *
 * Credentials (#1234): the profile is loaded the way `unidrive auth` loads it. A seeded Secret Service
 * reference (`unidrive-secret-service-v1:<uuid>`, what a real profile has carried since #1196) resolves
 * through [internxtCredentialProtector], the shipped `InternxtProviderFactory` default. That default
 * ignores the test scrub's `unidrive.secret-service=off` (core/build.gradle.kts, Test scope — the property
 * blinds `CredentialProtectors.atRestDefaultOrNull`, not Internxt's own
 * `CredentialProtectors.forCurrentPlatform`), so the opt-in here is explicit and form-dependent: plain
 * JSON keeps the protector off — the nightly's shape (`nightly.yml` writes its repo secret as plain
 * JSON), which must not grow a keyring write on the keyring-less runner. A vault-key-sealed profile
 * (`unidrive-keyed-v1:`) stays unsupported here: the test JVM holds no vault key.
 *
 * Visibility (#1235): Internxt's folder-content and delta routes lag the create — the folder create
 * returning 201 does not mean the next content GET answers — the same eventual consistency documented
 * for the trash listing (`LAGGING_LISTING_WINDOW`). Every visibility point polls [awaitVisible]
 * (90 s deadline, 3 s interval, failure names the last observation) instead of asserting immediate
 * visibility; the asserted conditions themselves are unchanged.
 *
 * Local run against the developer's own (sealed) profile:
 *   1. The test task scrubs HOME to `core/providers/internxt/build/test-home` (core/build.gradle.kts,
 *      Test scope), so the profile lives at `<test-home>/.config/unidrive/internxt_test/`. Seed it from
 *      the real profile either by unsealing the reference (`secret-tool lookup application unidrive
 *      credential <sha256 hex of the real credentials.json's canonical path> revision <uuid>`, written
 *      mode 0600, never printed or logged) or by symlinking the profile directory in — a reference is
 *      bound to the file's canonical path, so a *copied* reference resolves to nothing.
 *   2. Forward the env var into a fresh JVM (the Gradle daemon inherits the env it was started with):
 *      `UNIDRIVE_INTEGRATION_TESTS=true ./gradlew --no-daemon -q --console=plain :providers:internxt:test
 *      --tests 'org.krost.unidrive.internxt.InternxtSmokeLiveTest' --rerun` — seeded files are not
 *      tracked task inputs, so `--rerun` is required every time.
 *
 * Hand-validated 2026-12-02 against `internxt_test` (#189).
 */
class InternxtSmokeLiveTest {
    // #1235: the upper lag the smoke tolerates per visibility point and how often it re-observes.
    private val visibilityDeadlineMs = 90_000L
    private val visibilityPollIntervalMs = 3_000L

    private val profile = System.getenv("UNIDRIVE_LIVE_INTERNXT_PROFILE") ?: "internxt_test"
    private val tokenPath = defaultTokenPath(profile)

    private fun assumeLive() {
        assumeTrue(
            "Set UNIDRIVE_INTEGRATION_TESTS=true and provide $profile credentials to run this smoke",
            System.getenv("UNIDRIVE_INTEGRATION_TESTS")?.toBoolean() == true &&
                Files.exists(tokenPath.resolve("credentials.json")),
        )
    }

    /**
     * #1234: the protector of the seeded credentials.json, read from the file's on-disk form alone
     * ([AtRestProtection] never decodes and never logs). Secret Service reference → the platform
     * protector, i.e. exactly what `unidrive auth` uses; anything else (plain JSON above all) → null,
     * so a plaintext seed parses without touching a keyring.
     */
    private fun credentialsProtector(): CredentialProtector? =
        when (AtRestProtection.ofFile(tokenPath.resolve("credentials.json"))) {
            AtRestProtection.SECRET_SERVICE -> internxtCredentialProtector()
            else -> null
        }

    private suspend fun withProvider(block: suspend (InternxtProvider, String) -> Unit) {
        val provider = InternxtProvider(InternxtConfig(credentialProtector = credentialsProtector(), tokenPath = tokenPath))
        provider.authenticate()
        val folder = "/ud-smoke-${System.currentTimeMillis()}"
        provider.createFolder(folder)
        // #1235: the create returned, but the folder is not listable yet — getMetadata resolves through the
        // parent's content listing, the same route the sync's scope-root lookup walks, so no test starts
        // before the folder answers there.
        awaitVisible("smoke folder $folder in the drive listing") {
            runCatching { provider.getMetadata(folder) }.getOrNull()
        }
        try {
            block(provider, folder)
        } finally {
            runCatching { provider.delete(folder) }
            provider.close()
        }
    }

    /**
     * #1235: re-observes [observe] every [visibilityPollIntervalMs] until it yields a value or the
     * [visibilityDeadlineMs] deadline passes, then fails naming [what], the elapsed time and the last
     * observation (a lagging route's error, e.g. the fresh folder's content-listing 404). The caller's
     * condition is unchanged — it is the same assertion, just given the deadline instead of demanding
     * immediate visibility. A route error is retried like an absent answer, so the failure message shows
     * the state the deadline actually ended on.
     */
    private suspend fun <T> awaitVisible(
        what: String,
        observe: suspend () -> T?,
    ): T {
        val startedAt = System.currentTimeMillis()
        var lastObservation = "nothing observed yet"
        while (true) {
            val elapsedMs = System.currentTimeMillis() - startedAt
            try {
                observe()?.let { return it }
                lastObservation = "absent"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastObservation = "${e::class.simpleName}: ${e.message}"
            }
            if (elapsedMs >= visibilityDeadlineMs) {
                error("$what did not become visible within ${visibilityDeadlineMs / 1000} s (polled for $elapsedMs ms); last observation: $lastObservation")
            }
            kotlinx.coroutines.delay(visibilityPollIntervalMs)
        }
    }

    /** The folder's content listing answers (a fresh folder's content route 404s for a while after its create). */
    private suspend fun awaitContentListingAnswers(provider: InternxtProvider, folder: String) {
        awaitVisible("content listing of $folder") {
            runCatching { provider.listChildren(folder); Unit }.getOrNull()
        }
    }

    private fun tempFile(content: String): Path = TestScratch.file("ud-smoke", ".txt").also { Files.writeString(it, content) }

    @Test
    fun `delete removes the remote file`() {
        assumeLive()
        runBlocking {
            withProvider { provider, folder ->
                val path = "$folder/to-delete.txt"
                val src = tempFile("delete me")
                try {
                    provider.upload(src, path, existingRemoteId = null)
                    awaitVisible("to-delete.txt in $folder") {
                        provider.listChildren(folder).find { it.name == "to-delete.txt" }
                    }
                    provider.delete(path)
                    awaitVisible("to-delete.txt gone from the folder listing of $folder after delete") {
                        if (provider.listChildren(folder).none { it.name == "to-delete.txt" }) Unit else null
                    }
                } finally {
                    Files.deleteIfExists(src)
                }
            }
        }
    }

    @Test
    fun `delta reports a file uploaded after the cursor was taken`() {
        assumeLive()
        runBlocking {
            withProvider { provider, folder ->
                var page = provider.delta(null)
                while (page.hasMore) page = provider.delta(page.cursor)
                val cursor = page.cursor

                val path = "$folder/after-cursor.txt"
                val src = tempFile("new after cursor")
                try {
                    provider.upload(src, path, existingRemoteId = null)
                    // #1235: the incremental delta from the taken cursor is drained from scratch on every
                    // poll — the same full drain the immediate version ran once — until it carries the file.
                    val seen = awaitVisible("after-cursor.txt in the incremental delta from the taken cursor") {
                        var next = provider.delta(cursor)
                        val drained = next.items.toMutableList()
                        while (next.hasMore) {
                            next = provider.delta(next.cursor)
                            drained.addAll(next.items)
                        }
                        drained.find { it.path.removePrefix("/") == path.removePrefix("/") && !it.deleted }
                    }
                    assertNotNull(
                        seen,
                        "incremental delta must contain the file uploaded after the cursor",
                    )
                } finally {
                    Files.deleteIfExists(src)
                }
            }
        }
    }

    @Test
    fun `sync uploads a new local file and the bytes round-trip`() {
        assumeLive()
        runBlocking {
            withProvider { provider, folder ->
                withEngine(provider, folder) { engine, syncRoot ->
                    val content = "local create ${System.currentTimeMillis()}"
                    val rel = folder.removePrefix("/") + "/local-create.txt"
                    val local = syncRoot.resolve(rel)
                    Files.createDirectories(local.parent)
                    Files.writeString(local, content)

                    // #1235: the gather lists the scope folder's content itself and a fresh folder's
                    // content route 404s for a while — the sync must not start into that window.
                    awaitContentListingAnswers(provider, folder)
                    engine.syncOnce()

                    awaitVisible("local-create.txt in $folder after the sync uploaded it") {
                        provider.listChildren(folder).find { it.name == "local-create.txt" }
                    }

                    val dest = TestScratch.file("ud-smoke-dl", ".txt")
                    try {
                        provider.download("$folder/local-create.txt", dest)
                        assertContentEquals(content.toByteArray(), Files.readAllBytes(dest))
                    } finally {
                        Files.deleteIfExists(dest)
                    }
                }
            }
        }
    }

    @Test
    fun `sync downloads a remote file and then applies its remote delete`() {
        assumeLive()
        runBlocking {
            withProvider { provider, folder ->
                withEngine(provider, folder) { engine, syncRoot ->
                    val remote = "$folder/remote-create.txt"
                    val src = tempFile("remote create")
                    try {
                        provider.upload(src, remote, existingRemoteId = null)
                    } finally {
                        Files.deleteIfExists(src)
                    }
                    val local = syncRoot.resolve(remote.removePrefix("/"))

                    // #1235: the gather must see the file in the scope folder's listing for it to download,
                    // so the listing has to answer with the file before the sync starts.
                    awaitVisible("remote-create.txt in $folder before the sync") {
                        provider.listChildren(folder).find { it.name == "remote-create.txt" }
                    }
                    engine.syncOnce()
                    assertTrue(Files.exists(local), "remote file must appear locally after sync")
                    assertEquals("remote create", Files.readString(local))

                    provider.delete(remote)
                    // Same for the delete: the gather must see it gone from the listing before it applies.
                    awaitVisible("remote-create.txt gone from the folder listing of $folder after delete") {
                        if (provider.listChildren(folder).none { it.name == "remote-create.txt" }) Unit else null
                    }
                    engine.syncOnce()
                    assertFalse(Files.exists(local), "remote delete must remove the local file after sync")
                }
            }
        }
    }

    private suspend fun withEngine(
        provider: CloudProvider,
        folder: String,
        block: suspend (SyncEngine, Path) -> Unit,
    ) {
        val syncRoot = TestScratch.directory("ud-smoke-root")
        val dbDir = TestScratch.directory("ud-smoke-db")
        val db = StateDatabase(dbDir.resolve("state.db"))
        db.initialize()
        try {
            val engine =
                SyncEngine(
                    provider = provider,
                    db = db,
                    syncRoot = syncRoot,
                    conflictPolicy = ConflictPolicy.KEEP_BOTH,
                    reporter = ProgressReporter.Silent,
                    syncPaths = listOf(folder),
                    standingScope = listOf(folder),
                )
            block(engine, syncRoot)
        } finally {
            db.close()
            syncRoot.toFile().deleteRecursively()
            dbDir.toFile().deleteRecursively()
        }
    }
}
