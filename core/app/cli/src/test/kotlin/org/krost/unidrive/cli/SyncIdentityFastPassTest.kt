package org.krost.unidrive.cli

import kotlinx.coroutines.delay
import org.krost.unidrive.AccountOwner
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.localfs.LocalFsProvider
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1400: the one-shot sync ends in [System.exit] (`SyncCommand`'s exit path), and the
 * background identity job ([AccountOwner.recordInBackground]) overlaps the pass. A pass that ends before the
 * provider answered must not reach that exit with the lookup still running — neither the `account_id` nor the
 * `account_id_none` note would be recorded, and every short sync would repeat the call.
 *
 * The fixture runs the real one-shot `sync` in a forked JVM (the CliSmokeTest pattern): the run's exit is
 * [System.exit], which no in-process test can survive. The child drives a `Main` subclass whose provider is the
 * repo's `localfs` one with the identity answer delayed past the end of a fast empty pass (`Main` is open for
 * exactly this fake-provider pattern, see ShareCommandTest), so the lookup is provably still in flight when the
 * pass ends.
 *
 * Two invariants, one test each:
 * - the identity outcome persists across the exit: the drained job's answer is on disk when the run is over;
 * - the drain never holds the exit: a provider that never answers is bounded by the fetch's own
 *   [AccountOwner.RECORD_TIMEOUT_MS], the run still exits, and a timeout is recorded as neither an id nor a
 *   no-id note.
 */
class SyncIdentityFastPassTest {
    /**
     * The empty localfs pass ends in well under the 5 s identity delay, so the lookup is in flight at the exit;
     * the delay then lands inside the fetch's own 10 s timeout, so a drained run records the answer.
     */
    @Test
    fun `the identity outcome persists across a fast pass exit`() {
        val scratch = TestScratch.directory("fp1400")
        val child = runChildSync(scratch, profile = "fastpass-a", identityDelayMs = 5_000)

        assertEquals(0, child.exitCode, "the one-shot sync exits 0:\n${child.output}")
        assertEquals(
            "user-1",
            AccountOwner.read(profileDir(scratch, "fastpass-a")),
            "the answer that came after the pass was still recorded before the exit:\n${child.output}",
        )
    }

    /**
     * Wall-clock bound: the child exits bounded by the fetch timeout + drain (≈ 11-13 s), not hung; 30 s leaves
     * the JVM start and the pass plenty of headroom without ever excusing an unbounded wait.
     */
    @Test
    fun `a provider that never answers does not hold the exit past the drain bound`() {
        val scratch = TestScratch.directory("fp1400-never")
        val child = runChildSync(scratch, profile = "fastpass-b", identityDelayMs = 600_000)

        assertTrue(child.exited, "the run still exits when the provider never answers (fetch timeout, then the drain):\n${child.output}")
        assertTrue(child.wallMs < 30_000, "the exit is bounded, not held by the drain; took ${child.wallMs} ms:\n${child.output}")
        val profileDir = profileDir(scratch, "fastpass-b")
        assertNull(AccountOwner.read(profileDir), "a timeout records no id:\n${child.output}")
        assertFalse(
            Files.exists(profileDir.resolve(AccountOwner.NO_ID_FILE_NAME)),
            "a timeout is not remembered as a no-id answer:\n${child.output}",
        )
    }

    // ── the fixture ──────────────────────────────────────────────────────────

    /** The profile folder the run writes its account files into: the config dir's, named after the profile. */
    private fun profileDir(
        scratch: Path,
        profile: String,
    ): Path = scratch.resolve("config").resolve(profile)

    private class ChildRun(
        val exitCode: Int?,
        val output: String,
        val wallMs: Long,
    ) {
        val exited: Boolean get() = exitCode != null
    }

    /** One one-shot `sync` of a `localfs` profile in a child JVM, whose [SyncIdentityFastPassChildMain] delays the identity answer. */
    private fun runChildSync(
        scratch: Path,
        profile: String,
        identityDelayMs: Long,
        timeoutMs: Long = 45_000,
    ): ChildRun {
        val syncRoot = Files.createDirectories(scratch.resolve("sync-root"))
        val remote = Files.createDirectories(scratch.resolve("remote"))
        val configDir = Files.createDirectories(scratch.resolve("config"))
        Files.writeString(
            configDir.resolve("config.toml"),
            """
            |[providers.$profile]
            |type = "localfs"
            |mode = "mirror"
            |sync_root = "${syncRoot.toString().replace('\\', '/')}"
            |root_path = "${remote.toString().replace('\\', '/')}"
            """.trimMargin() + "\n",
        )
        // The toolchain's java, not whatever `java` is on the PATH: the child runs classes compiled for it.
        val javaBin =
            Path.of(
                System.getProperty("java.home"),
                "bin",
                if (System.getProperty("os.name").lowercase().contains("windows")) "java.exe" else "java",
            ).toString()
        val proc =
            ProcessBuilder(
                javaBin,
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                System.getProperty("java.class.path"),
                SyncIdentityFastPassChildMain::class.java.name,
                configDir.toString(),
                profile,
                remote.toString(),
                identityDelayMs.toString(),
            )
                // profileDataDir reads HOME: the child's data folder (conflict backups) stays inside the scratch.
                .apply { environment()["HOME"] = scratch.toString() }
                .redirectErrorStream(true)
                .start()
        val start = System.currentTimeMillis()
        val exited = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        val wallMs = System.currentTimeMillis() - start
        if (!exited) proc.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        val output = runCatching { proc.inputStream.bufferedReader().readText() }.getOrDefault("")
        return ChildRun(if (exited) proc.exitValue() else null, output, wallMs)
    }
}

/**
 * The forked JVM of [SyncIdentityFastPassTest]: the real one-shot `sync` against a `localfs` provider whose
 * identity answer comes [delayMs] after it is asked — after the fast pass has ended. Runs until the run's
 * [System.exit]. Args: config dir, profile, the provider's root_path, the delay in ms.
 */
object SyncIdentityFastPassChildMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val provider = DelayedIdentityProvider(LocalFsProvider(Path.of(args[2])), delayMs = args[3].toLong())
        val main =
            object : Main() {
                override fun createProvider(): CloudProvider = provider
            }
        CommandLine(main).execute("-c", args[0], "-p", args[1], "sync")
    }

    /** The identity answer is what the fixture delays; everything else is the plain localfs provider. */
    private class DelayedIdentityProvider(
        private val inner: LocalFsProvider,
        private val delayMs: Long,
    ) : CloudProvider by inner {
        override suspend fun currentAccountId(): String? {
            delay(delayMs)
            return "user-1"
        }
    }
}
