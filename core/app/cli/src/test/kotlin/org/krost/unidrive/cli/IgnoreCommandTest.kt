package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncEngine
import org.krost.unidrive.sync.ignore.IgnoreSettings
import org.krost.unidrive.sync.ignore.UploadIgnore
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `unidrive ignore check <path> [--json]` (#36, IG-6): the verdict of the profile's ignore rules for one path, in the
 * reply's own shape (`IgnoreRpcHandler.verdictOf`). The daemonless tests run against localfs profiles — a mirror whose
 * rule files lie in its sync root, a mount whose rule file lies in its hydration cache — so the answer needs no daemon;
 * the daemon route is pinned against a real authenticated [org.krost.unidrive.sync.IpcServer] in the daemon test.
 */
class IgnoreCommandTest {
    private class Run(
        val exit: Int,
        val out: String,
        val err: String,
    )

    /** A localfs mirror profile in a scratch config dir; [root] is its sync root, [remote] its (separate) cloud folder. */
    private class Profile(
        val configDir: Path,
        val root: Path,
        val remote: Path,
    ) {
        fun run(
            path: String,
            vararg args: String,
        ): Run {
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val originalOut = System.out
            val originalErr = System.err
            try {
                System.setOut(PrintStream(out, true, Charsets.UTF_8))
                System.setErr(PrintStream(err, true, Charsets.UTF_8))
                val exit =
                    CommandLine(Main()).execute(
                        "-c",
                        configDir.toString(),
                        "-p",
                        "test",
                        "ignore",
                        "check",
                        path,
                        *args,
                    )
                return Run(exit, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
            } finally {
                System.setOut(originalOut)
                System.setErr(originalErr)
            }
        }
    }

    private fun withProfile(
        mode: String = "mirror",
        extraConfig: String = "",
        body: (Profile) -> Unit,
    ) {
        val configDir = TestScratch.directory("ignore-check-config")
        val root = Files.createDirectories(configDir.resolve("local"))
        val remote = Files.createDirectories(configDir.resolve("remote"))
        val modeLine = if (mode.isEmpty()) "" else "mode = \"$mode\"\n"
        Files.writeString(
            configDir.resolve("config.toml"),
            """
            [providers.test]
            type = "localfs"
            ${modeLine}sync_root = "${root.toString().replace('\\', '/')}"
            root_path = "${remote.toString().replace('\\', '/')}"
            $extraConfig
            """.trimIndent() + "\n",
        )
        try {
            body(Profile(configDir, root, remote))
        } finally {
            configDir.toFile().deleteRecursively()
        }
    }

    private fun verdict(run: Run): JsonObject = Json.parseToJsonElement(run.out.trim().lines().last()).jsonObject

    private fun JsonObject.str(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content

    // ── the four invariants of the epic ──────────────────────────────────────────

    @Test
    fun `ignore check names the rule file and line that ignores a path`() {
        withProfile { p ->
            Files.writeString(p.root.resolve(".unidrive.ignore"), "*.log\n")
            Files.createDirectories(p.root.resolve("proj"))
            Files.writeString(p.root.resolve("proj/app.log"), "x")
            val json = p.run(p.root.resolve("proj/app.log").toString(), "--json")
            assertEquals(0, json.exit, json.err)
            val v = verdict(json)
            assertEquals("true", v.str("ok"))
            assertEquals("/proj/app.log", v.str("path"), "the path comes back in its logical form")
            assertEquals("true", v.str("excluded"))
            assertEquals("true", v.str("ignored"))
            assertEquals("unidrive_ignore", v.str("layer"))
            assertEquals("/.unidrive.ignore", v.str("file"))
            assertEquals(1, v.getValue("line").jsonPrimitive.content.toInt())
            assertEquals("*.log", v.str("pattern"))
            assertEquals("/proj/app.log", v.str("decided_at"))

            val human = p.run(p.root.resolve("proj/app.log").toString())
            assertEquals(0, human.exit, human.err)
            assertTrue(human.out.contains("/.unidrive.ignore:1"), human.out)
            assertTrue(human.out.contains("*.log"), human.out)
        }
    }

    @Test
    fun `ignore check says not ignored for a path no rule matches`() {
        withProfile { p ->
            Files.writeString(p.root.resolve(".unidrive.ignore"), "*.log\n")
            val json = p.run(p.root.resolve("docs/note.txt").toString(), "--json")
            assertEquals(0, json.exit, json.err)
            val v = verdict(json)
            assertEquals("false", v.str("excluded"))
            assertEquals("false", v.str("ignored"))
            assertEquals(null, v.str("layer"))
            assertEquals(null, v.str("file"))
            assertEquals(null, v.str("exclude_pattern"))

            val human = p.run(p.root.resolve("docs/note.txt").toString())
            assertEquals(0, human.exit, human.err)
            assertTrue(human.out.contains("not ignored"), human.out)
        }
    }

    @Test
    fun `ignore check honours a negation in a closer rule file`() {
        withProfile { p ->
            Files.writeString(p.root.resolve(".unidrive.ignore"), "*.log\n")
            Files.createDirectories(p.root.resolve("proj"))
            Files.writeString(p.root.resolve("proj/.unidrive.ignore"), "!kept.log\n")
            val json = p.run(p.root.resolve("proj/kept.log").toString(), "--json")
            assertEquals(0, json.exit, json.err)
            val v = verdict(json)
            assertEquals("false", v.str("ignored"))
            assertEquals("false", v.str("excluded"), "no exclude_patterns are configured, so the negation decides alone")
            assertEquals("unidrive_ignore", v.str("layer"))
            assertEquals("/proj/.unidrive.ignore", v.str("file"))
            assertEquals("!kept.log", v.str("pattern"))
        }
    }

    @Test
    fun `ignore check on a path outside the profile fails with a usage error`() {
        withProfile { p ->
            val outside = p.remote.resolve("elsewhere.txt")
            Files.writeString(outside, "x")
            val json = p.run(outside.toString(), "--json")
            assertEquals(2, json.exit, "a path outside the profile is the caller's mistake: exit 2")
            assertEquals("false", verdict(json).str("ok"))
            assertEquals("outside_profile", verdict(json).str("error"))
            assertEquals("", json.out.substringBefore("{"), "nothing but the refusal is printed")

            val human = p.run(outside.toString())
            assertEquals(2, human.exit, human.err)
            assertTrue(human.err.contains("outside the profile"), human.err)
            assertEquals("", human.out)
        }
    }

    // ── the invariants beside them ───────────────────────────────────────────────

    @Test
    fun `ignore check stats an existing folder and applies a directory-only rule to it`() {
        withProfile { p ->
            Files.writeString(p.root.resolve(".unidrive.ignore"), "build/\n")
            Files.createDirectories(p.root.resolve("build"))
            val json = p.run(p.root.resolve("build").toString(), "--json")
            assertEquals(0, json.exit, json.err)
            val v = verdict(json)
            assertEquals("true", v.str("ignored"), "build exists as a directory, so is_dir comes from the file system")
            assertEquals("build/", v.str("pattern"))
            assertEquals("/build", v.str("decided_at"))
        }
    }

    @Test
    fun `ignore check on a modeless profile is refused like every command`() {
        withProfile(mode = "") { p ->
            val file = Files.writeString(p.root.resolve("a.txt"), "x")
            val json = p.run(file.toString(), "--json")
            assertEquals(78, json.exit, "the hosting-contract refusal, as every mode-bound command answers it")
            assertEquals("mode_missing", verdict(json).str("error"))
        }
    }

    @Test
    fun `ignore check answers a built-in default as the default layer and never as an exclude pattern`() {
        withProfile { p ->
            Files.createDirectories(p.root.resolve("notes"))
            val file = Files.writeString(p.root.resolve("notes/.a.swp"), "x")
            val json = p.run(file.toString(), "--json")
            assertEquals(0, json.exit, json.err)
            val v = verdict(json)
            assertEquals("true", v.str("excluded"))
            assertEquals("default", v.str("layer"), "*.swp is a built-in content default")
            assertEquals(null, v.str("exclude_pattern"), "the built-in defaults belong to the default layer, not to exclude_patterns")
            assertEquals(null, v.str("file"))
        }
    }

    @Test
    fun `ignore check answers a configured exclude_patterns entry as the exclude pattern`() {
        withProfile(extraConfig = "exclude_patterns = [\"*.private\"]") { p ->
            Files.createDirectories(p.root.resolve("conf"))
            val file = Files.writeString(p.root.resolve("conf/app.private"), "x")
            val json = p.run(file.toString(), "--json")
            assertEquals(0, json.exit, json.err)
            val v = verdict(json)
            assertEquals("true", v.str("excluded"))
            assertEquals("false", v.str("ignored"), "an exclude_patterns entry is not an ignore rule")
            assertEquals(null, v.str("layer"))
            assertEquals("*.private", v.str("exclude_pattern"))
        }
    }

    // A mirror answers from its sync root beside its state.db rows: the row that says a rule file's bytes are not
    // on this computer holds its folder back, as the daemon's ruleFileNotDownloaded does before its download.
    @Test
    fun `ignore check on a mirror holds a cloud-only rule file's folder back`() {
        withProfile { p ->
            Files.createDirectories(p.root.resolve("proj"))
            val file = Files.writeString(p.root.resolve("proj/app.log"), "x")
            val db = StateDatabase(Files.createDirectories(p.configDir.resolve("test")).resolve("state.db"))
            db.initialize()
            try {
                db.upsertEntry(cloudOnlyRow("/proj/.unidrive.ignore"))
            } finally {
                db.close()
            }
            val json = p.run(file.toString(), "--json")
            assertEquals(0, json.exit, json.err)
            val v = verdict(json)
            assertEquals("true", v.str("ignored"), "the rule file's bytes are not here and are not downloaded here")
            assertEquals("unreadable", v.str("layer"))
            assertEquals("/proj/.unidrive.ignore", v.str("file"))
            assertEquals(null, v.str("line"))
            assertEquals(null, v.str("pattern"))
            assertTrue(v.str("reason")!!.contains("not downloaded"), v.str("reason"))
        }
    }

    // What the rows say of a file the cloud holds that this computer has not downloaded.
    private fun cloudOnlyRow(path: String) =
        SyncEntry(
            path = path,
            remoteId = "r-$path",
            remoteHash = null,
            remoteSize = 5,
            remoteModified = null,
            localMtime = null,
            localSize = null,
            isFolder = false,
            isPinned = false,
            isHydrated = false,
            lastSynced = Instant.now(),
        )

    // A mount reads its rule files from the hydration cache, not from the root: the rule file exists only there,
    // so the verdict can come from nowhere else. No state.db: the cache copy is read as it lies.
    @Test
    fun `ignore check on a mount profile reads its rules from the hydration cache`() {
        withProfile(mode = "mount") { p ->
            Files.createDirectories(p.root.resolve("proj"))
            val cacheRoot = TestScratch.directory("ignore-check-cache")
            val previousCacheRoot = IgnoreCommand.Hooks.cacheRoot
            IgnoreCommand.Hooks.cacheRoot = { cacheRoot }
            try {
                val cacheDir = SyncEngine.hydrationCacheRoot(cacheRoot, "test")
                Files.createDirectories(cacheDir)
                Files.writeString(cacheDir.resolve(".unidrive.ignore"), "*.log\n")
                val json = p.run(p.root.resolve("proj/app.log").toString(), "--json")
                assertEquals(0, json.exit, json.err)
                val v = verdict(json)
                assertEquals("true", v.str("ignored"), "the rule file lies in the hydration cache, not in the root")
                assertEquals("unidrive_ignore", v.str("layer"))
                assertEquals("/.unidrive.ignore", v.str("file"))
                assertEquals("*.log", v.str("pattern"))
            } finally {
                IgnoreCommand.Hooks.cacheRoot = previousCacheRoot
                cacheRoot.toFile().deleteRecursively()
            }
        }
    }

    // ── the daemon route ─────────────────────────────────────────────────────────

    /**
     * With a daemon the answer is the daemon's own: the command sends `ignore.explain` over a read-scope connection and
     * prints what it answers. The fake daemon's rules differ from the sync root's (`dist/` there, `*.log` here), so a
     * locally computed verdict could not pass this by accident.
     */
    @Test
    fun `ignore check asks the running daemon and prints its reply`() {
        withProfile { p ->
            Files.writeString(p.root.resolve(".unidrive.ignore"), "*.log\n")
            Files.createDirectories(p.root.resolve("proj"))
            Files.writeString(p.root.resolve("proj/app.log"), "x")
            val profileDir = Files.createDirectories(p.configDir.resolve("test"))
            val lock = ProcessLock(profileDir.resolve(".lock"))
            assertTrue(lock.tryLock(ProcessLock.Mode.DAEMON), "the test's fake daemon holds the profile")
            val socket = TestScratch.directory("ignore-check-sock").resolve("test.sock")
            val previousSocket = IgnoreCommand.Hooks.socketPath
            IgnoreCommand.Hooks.socketPath = { socket }
            class Recorded(
                val scope: String?,
                val request: String,
            )

            val requests = java.util.Collections.synchronizedList(mutableListOf<Recorded>())
            // The daemon's own rules, held in memory: they do not name *.log, so the verdict differs from the local one.
            val source =
                object : org.krost.unidrive.sync.ignore.IgnoreFileSource {
                    override fun probe(path: String) =
                        if (path == ".unidrive.ignore") {
                            org.krost.unidrive.sync.ignore.RuleFileProbe.Present(6L, 1L)
                        } else {
                            org.krost.unidrive.sync.ignore.RuleFileProbe.Absent
                        }

                    override fun read(
                        path: String,
                        maxBytes: Long,
                    ): ByteArray? = "dist/\n".toByteArray()
                }
            val handler =
                IgnoreRpcHandler(
                    UploadIgnore(source, IgnoreSettings(honorGitignore = false)),
                ) { null }
            val job = kotlinx.coroutines.Job()
            val server = org.krost.unidrive.sync.IpcServer(socketPath = socket, auth = IpcAuth.issue(profileDir, "test", "test-engine"))
            server.registerHandler("ignore.explain") { conn, json ->
                requests += Recorded(server.scopeOf(conn), json)
                handler.explain(json)
            }
            try {
                kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    server.start(kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext + job))
                    val run = p.run(p.root.resolve("proj/app.log").toString(), "--json")
                    assertEquals(0, run.exit, run.err)
                    val v = verdict(run)
                    assertEquals("false", v.str("ignored"), "the answer is the daemon's rules, not the sync root's")
                    assertEquals("false", v.str("excluded"))
                    val sent = requests.single()
                    assertEquals("read", sent.scope, "a read verb needs no full-scope connection")
                    val request = Json.parseToJsonElement(sent.request).jsonObject
                    assertEquals("ignore.explain", request.str("verb"))
                    assertEquals("/proj/app.log", request.str("path"), "the local path arrives in its logical form")
                    assertEquals("false", request.str("is_dir"))
                }
            } finally {
                IgnoreCommand.Hooks.socketPath = previousSocket
                server.close()
                job.cancel()
                lock.unlock()
                socket.parent.toFile().deleteRecursively()
            }
        }
    }
}
