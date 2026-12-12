package org.krost.unidrive.cli

import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `pin`, `unpin`, `get` and `free` work on a mirror profile's sync root. On a mount profile the hydrated bytes live in
 * the daemon's cache, not in the sync root, and nothing reads a pin rule, so each of the four refuses with the mode
 * gate: exit 78, the mode message, nothing touched — after the checks on the options and before the profile lock.
 *
 * The CLI runs as a subprocess, as in [SweepCommandTest]: the gate ends in `System.exit`.
 */
class MountVerbModeRefusalTest {
    private class Run(val exit: Int, val output: String)

    /** A localfs profile named [NAME] with an empty sync root, as a mount profile leaves it. */
    private class Profile(
        val configDir: Path,
        val profileDir: Path,
        val syncRoot: Path,
        val remote: Path,
    ) {
        val file: Path get() = syncRoot.resolve(FILE)

        /** What `unidrive -p <profile> <args>` printed (stdout and stderr together) and exited with. */
        fun run(vararg args: String): Run {
            val process =
                ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    // The CLI's shared log file goes under the scratch dir, not into the developer's.
                    "-Duser.home=${Files.createDirectories(configDir.resolve("home"))}",
                    "-jar", System.getProperty("unidrive.runtime.test.jar"),
                    "-c", configDir.toString(), "-p", NAME, *args,
                ).redirectErrorStream(true).start()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "`unidrive ${args.joinToString(" ")}` must terminate")
            return Run(process.exitValue(), process.inputStream.bufferedReader().readText())
        }

        fun <T> withDb(block: (StateDatabase) -> T): T {
            val db = StateDatabase(profileDir.resolve("state.db"))
            db.initialize()
            return try {
                block(db)
            } finally {
                db.close()
            }
        }
    }

    private fun withProfile(
        mode: String? = "mount",
        rootPath: Boolean = true,
        body: (Profile) -> Unit,
    ) {
        val configDir = TestScratch.directory("mount-verbs")
        try {
            val profileDir = Files.createDirectories(configDir.resolve(NAME))
            val remote = Files.createDirectories(configDir.resolve("remote"))
            val syncRoot = Files.createDirectories(profileDir.resolve("sync-root"))
            val modeLine = if (mode == null) "" else "mode = \"$mode\"\n"
            val rootLine = if (rootPath) "root_path = '${remote.toString().replace('\\', '/')}'\n" else ""
            Files.writeString(
                configDir.resolve("config.toml"),
                """
                [providers.$NAME]
                type = "localfs"
                ${modeLine}sync_root = '${syncRoot.toString().replace('\\', '/')}'
                $rootLine""".trimIndent() + "\n",
            )
            body(Profile(configDir, profileDir, syncRoot, remote))
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    private fun row(
        hydrated: Boolean,
        localSize: Long? = null,
        localMtime: Long? = null,
    ) = SyncEntry(
        path = "/$FILE",
        remoteId = "/$FILE",
        remoteHash = null,
        remoteSize = BYTES.size.toLong(),
        remoteModified = Instant.parse("2026-04-18T12:00:00Z"),
        localMtime = localMtime,
        localSize = localSize,
        isFolder = false,
        isPinned = false,
        isHydrated = hydrated,
        lastSynced = Instant.parse("2026-04-18T12:00:00Z"),
    )

    /** The first two sentences of the gate's message, as [Main.requireProfileMode] prints them. */
    private fun assertModeRefusal(
        run: Run,
        verb: String,
    ) {
        assertEquals(MODE_REFUSAL_EXIT, run.exit, run.output)
        assertTrue("Error: profile '$NAME' is a mount profile; '$verb' needs a mirror profile. Nothing was touched." in run.output, run.output)
    }

    @Test
    fun `free on a mount profile exits 78 with the mode message instead of failing on the sync root`() =
        withProfile { p ->
            // A row the mount hydrated: its copy is in the daemon's cache, not in the sync root.
            p.withDb { it.upsertEntry(row(hydrated = true)) }
            assertModeRefusal(p.run("free", "/$FILE"), "free")
        }

    @Test
    fun `get on a mount profile exits 78 with the mode message instead of answering Already hydrated`() =
        withProfile { p ->
            p.withDb { it.upsertEntry(row(hydrated = true)) }
            val run = p.run("get", "/$FILE")
            assertModeRefusal(run, "get")
            assertFalse("Already hydrated" in run.output, run.output)
        }

    @Test
    fun `pin on a mount profile exits 78 with the mode message instead of reporting the rule pinned`() =
        withProfile { p ->
            val run = p.run("pin", RULE)
            assertModeRefusal(run, "pin")
            assertFalse("Pinned:" in run.output, run.output)
        }

    @Test
    fun `unpin on a mount profile exits 78 with the mode message instead of reporting the rule removed`() =
        withProfile { p ->
            p.withDb { it.addPinRule(RULE, pinned = true) }
            val run = p.run("unpin", RULE)
            assertModeRefusal(run, "unpin")
            assertFalse("Unpinned:" in run.output, run.output)
        }

    @Test
    fun `free on a mount profile leaves a sync-root copy and its row as they were`() =
        withProfile { p ->
            Files.createDirectories(p.file.parent)
            Files.write(p.file, BYTES)
            val mtime = Files.getLastModifiedTime(p.file).toMillis()
            p.withDb { it.upsertEntry(row(hydrated = true, localSize = BYTES.size.toLong(), localMtime = mtime)) }
            val before = p.withDb { it.getEntry("/$FILE") }
            assertModeRefusal(p.run("free", "/$FILE"), "free")
            assertContentEquals(BYTES, Files.readAllBytes(p.file), "free must not dehydrate the copy")
            assertEquals(before, p.withDb { it.getEntry("/$FILE") }, "free must not write the row")
        }

    @Test
    fun `get on a mount profile writes nothing into the sync root and leaves the row as it was`() =
        withProfile { p ->
            val remoteFile = p.remote.resolve(FILE)
            Files.createDirectories(remoteFile.parent)
            Files.write(remoteFile, BYTES)
            p.withDb { it.upsertEntry(row(hydrated = false)) }
            val before = p.withDb { it.getEntry("/$FILE") }
            assertModeRefusal(p.run("get", "/$FILE"), "get")
            assertFalse(Files.exists(p.file), "get must not download into a mount profile's sync root")
            assertEquals(before, p.withDb { it.getEntry("/$FILE") }, "get must not write the row")
        }

    // The gate comes before the state database is opened, not only before a write: the other no-write tests open
    // state.db themselves, so a gate moved below db.initialize() but above the write would pass them.
    @Test
    fun `the four verbs open no state database on a fresh mount profile`() =
        withProfile { p ->
            for (args in listOf(listOf("free", "/$FILE"), listOf("get", "/$FILE"), listOf("pin", RULE), listOf("unpin", RULE))) {
                assertModeRefusal(p.run(*args.toTypedArray()), args.first())
                assertFalse(Files.exists(p.profileDir.resolve("state.db")), "${args.first()} must not create state.db")
            }
        }

    @Test
    fun `pin on a mount profile writes no pin rule`() =
        withProfile { p ->
            assertModeRefusal(p.run("pin", RULE), "pin")
            assertTrue(p.withDb { it.getPinRules() }.isEmpty(), "pin must not write a rule")
        }

    @Test
    fun `unpin on a mount profile leaves the pin rules as they were`() =
        withProfile { p ->
            p.withDb {
                it.addPinRule(RULE, pinned = true)
                it.addPinRule("$RULE.keep", pinned = true)
            }
            val before = p.withDb { it.getPinRules() }
            assertModeRefusal(p.run("unpin", RULE), "unpin")
            assertEquals(before, p.withDb { it.getPinRules() }, "unpin must not remove a rule")
        }

    @Test
    fun `a bad option is refused with the usage error before the mode gate on a mount profile`() =
        withProfile { p ->
            val concurrency = p.run("get", "/$FILE", "--concurrency", "0")
            assertEquals(2, concurrency.exit, concurrency.output)
            assertTrue("--concurrency must be > 0" in concurrency.output, concurrency.output)
            val delay = p.run("get", "/$FILE", "--delay-ms", "-1")
            assertEquals(2, delay.exit, delay.output)
            assertTrue("--delay-ms must be >= 0" in delay.output, delay.output)
            for (verb in listOf("pin", "unpin")) {
                val empty = p.run(verb, "")
                assertEquals(2, empty.exit, empty.output)
                assertTrue("glob pattern must not be empty" in empty.output, empty.output)
            }
        }

    @Test
    fun `the mode gate comes before the profile lock`() =
        withProfile { p ->
            p.withDb {
                it.upsertEntry(row(hydrated = true))
                it.addPinRule(RULE, pinned = true)
            }
            val holder = ProcessLock(p.profileDir.resolve(".lock"))
            assertTrue(holder.tryLock(ProcessLock.Mode.SYNC))
            try {
                assertModeRefusal(p.run("free", "/$FILE"), "free")
                assertModeRefusal(p.run("get", "/$FILE"), "get")
                assertModeRefusal(p.run("pin", RULE), "pin")
                assertModeRefusal(p.run("unpin", RULE), "unpin")
            } finally {
                holder.unlock()
            }
        }

    @Test
    fun `the mode gate comes before the provider is built`() =
        withProfile(rootPath = false) { p ->
            // localfs without root_path: building the profile's provider is a configuration error.
            assertModeRefusal(p.run("get", "/$FILE"), "get")
        }

    @Test
    fun `get, free, pin and unpin refuse a profile without a mode with the modeless message`() =
        withProfile(mode = null) { p ->
            p.withDb { it.upsertEntry(row(hydrated = true)) }
            val runs = listOf("free" to "/$FILE", "get" to "/$FILE", "pin" to RULE, "unpin" to RULE)
            for ((verb, arg) in runs) {
                val run = p.run(verb, arg)
                assertEquals(MODE_REFUSAL_EXIT, run.exit, run.output)
                assertTrue("Error: profile '$NAME' has no mode." in run.output, run.output)
                assertTrue("Refusing '$verb' before anything was touched" in run.output, run.output)
            }
        }

    @Test
    fun `pin and unpin on a mirror profile still add and remove the rule`() =
        withProfile(mode = "mirror") { p ->
            val pin = p.run("pin", RULE)
            assertEquals(0, pin.exit, pin.output)
            assertEquals(listOf(RULE to true), p.withDb { it.getPinRules() })
            val unpin = p.run("unpin", RULE)
            assertEquals(0, unpin.exit, unpin.output)
            assertTrue(p.withDb { it.getPinRules() }.isEmpty(), unpin.output)
        }

    private companion object {
        const val NAME = "mounted"
        const val FILE = "d/f.bin"
        const val RULE = "x/*"
        val BYTES = ByteArray(1000) { (it % 251).toByte() }
        val MODE_REFUSAL_EXIT = Main().MODE_REFUSAL_EXIT
    }
}
