package org.krost.unidrive.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.FrozenNames
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcAuthClient
import org.krost.unidrive.sync.IpcEndpoint
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.testing.TestScratch
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * gkrost/universal-drive-core#1450 B1: `get` and `free` on a mount profile go through the profile's daemon
 * (`hydration.hydrate` / `hydration.dehydrate` with the owner token); with no daemon running they start it first, as
 * `mount` and `refresh` do. The CLI runs as a subprocess (its refusals end in `System.exit`), pointed by
 * `UNIDRIVE_IPC_DIR` at a socket folder inside the scratch folder. Most tests answer from a stand-in daemon in this JVM
 * (a real [IpcServer] with the profile's tokens, holding the profile lock as a daemon); two run a real `daemon run`.
 */
class MountGetFreeTest {
    private class Run(val exit: Int, val output: String)

    private class Asked(val verb: String, val scope: String?, val path: String?)

    private class Fixture(val scratch: Path) {
        val name = "mgf${ProcessHandle.current().pid() % 100000}"
        val configDir: Path = Files.createDirectories(scratch.resolve("config"))
        val profileDir: Path = Files.createDirectories(configDir.resolve(name))
        val remote: Path = Files.createDirectories(scratch.resolve("remote"))
        val syncRoot: Path = Files.createDirectories(scratch.resolve("sync-root"))
        val ipcDir: Path =
            Files.createDirectories(scratch.resolve("ipc")).also { dir ->
                // Owner-only, as the CLI requires of a UNIDRIVE_IPC_DIR folder.
                if (File.separatorChar == '/') Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
            }
        val tmp: Path = Files.createDirectories(scratch.resolve("t"))
        val home: Path = Files.createDirectories(scratch.resolve("home"))
        val socket: Path = ipcDir.resolve(FrozenNames.IPC_SOCKET_PREFIX + name + FrozenNames.IPC_SOCKET_SUFFIX)

        init {
            Files.writeString(
                configDir.resolve("config.toml"),
                """
                [providers.$name]
                type = "localfs"
                mode = "mount"
                sync_root = "${toml(syncRoot)}"
                root_path = "${toml(remote)}"
                exclude_patterns = ["*.tmp"]
                """.trimIndent() + "\n",
            )
        }

        fun cli(vararg args: String): ProcessBuilder {
            val builder =
                ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED",
                    "-Djava.io.tmpdir=$tmp",
                    "-Duser.home=$home",
                    "-jar", System.getProperty("unidrive.runtime.test.jar"),
                    "-c", configDir.toString(), "-p", name, *args,
                )
            val env = builder.environment()
            env.keys.removeIf { it.startsWith("UNIDRIVE_") || it.startsWith("XDG_") }
            env["UNIDRIVE_IPC_DIR"] = ipcDir.toString()
            env["HOME"] = home.toString()
            env["XDG_CACHE_HOME"] = Files.createDirectories(scratch.resolve("cache")).toString()
            env["XDG_DATA_HOME"] = Files.createDirectories(scratch.resolve("data")).toString()
            env["TMPDIR"] = tmp.toString()
            return builder
        }

        fun run(vararg args: String): Run {
            val process = cli(*args).redirectErrorStream(true).start()
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "`unidrive ${args.joinToString(" ")}` must terminate")
            return Run(process.exitValue(), process.inputStream.bufferedReader().readText())
        }
    }

    private fun withFixture(body: (Fixture) -> Unit) {
        // A short base: an AF_UNIX path holds about 100 bytes, and the test JVM's tmpdir is deep.
        val scratch = TestScratch.directory(if (File.separatorChar == '\\') Path.of(System.getProperty("java.io.tmpdir")) else Path.of("/tmp"), "mgf")
        try {
            body(Fixture(scratch))
        } finally {
            runCatching { scratch.toFile().deleteRecursively() }
        }
    }

    /**
     * A stand-in daemon: holds the profile lock as a daemon, answers `daemon.status` like one, and answers the
     * hydration verbs from [replies] (verb to a function of the request's path). Every hydration request is recorded.
     */
    private fun Fixture.withStandIn(
        replies: Map<String, (String?) -> String>,
        afterIssue: () -> Unit = {},
        body: (List<Asked>) -> Unit,
    ) {
        val lock = ProcessLock(profileDir.resolve(".lock"))
        assertTrue(lock.tryLock(ProcessLock.Mode.DAEMON))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = IpcServer(socketPath = socket, auth = IpcAuth.issue(profileDir, name, "test-engine"))
        afterIssue()
        val asked = Collections.synchronizedList(mutableListOf<Asked>())
        server.registerHandler("daemon.status") { _, _ -> """{"ok":true,"protocol_version":2}""" }
        for ((verb, reply) in replies) {
            server.registerHandler(verb) { conn, json ->
                val path = Json.parseToJsonElement(json).jsonObject.let { (it["path"] ?: it["prefix"])?.jsonPrimitive?.content }
                asked += Asked(verb, server.scopeOf(conn), path)
                reply(path)
            }
        }
        try {
            server.start(scope)
            body(asked)
        } finally {
            server.close()
            scope.cancel()
            lock.unlock()
        }
    }

    private fun fileEntry(path: String, excluded: Boolean = false) =
        """{"path":"$path","size":5,"mtime_ms":1,"folder":false,"hydrated":false${if (excluded) ",\"excluded\":true" else ""}}"""

    private fun folderEntry(path: String) = """{"path":"$path","size":0,"mtime_ms":1,"folder":true,"hydrated":false}"""

    private fun stat(entries: Map<String, String>): (String?) -> String = { path ->
        entries[path]?.let { """{"ok":true,"entry":$it}""" } ?: """{"ok":false,"error":"unknown_path"}"""
    }

    private val ok: (String?) -> String = { """{"ok":true}""" }

    // ── the daemon route, against a stand-in ───────────────────────────────────────

    @Test
    fun `free on a mount profile asks the daemon to dehydrate under the full scope and exits 0`() =
        withFixture { f ->
            f.withStandIn(mapOf("hydration.stat" to stat(mapOf("/d/f.bin" to fileEntry("/d/f.bin"))), "hydration.dehydrate" to ok)) { asked ->
                val run = f.run("free", "d/f.bin")
                assertEquals(0, run.exit, run.output)
                val dehydrate = asked.single { it.verb == "hydration.dehydrate" }
                assertEquals("full", dehydrate.scope, "a write verb needs the owner token")
                assertEquals("/d/f.bin", dehydrate.path)
                assertTrue("Freed /d/f.bin" in run.output, run.output)
            }
        }

    @Test
    fun `free on a mount profile reports busy while the file is open and exits 75`() =
        withFixture { f ->
            f.withStandIn(
                mapOf(
                    "hydration.stat" to stat(mapOf("/d/f.bin" to fileEntry("/d/f.bin"))),
                    "hydration.dehydrate" to { _ -> """{"ok":false,"error":"busy"}""" },
                ),
            ) { _ ->
                val run = f.run("free", "/d/f.bin")
                assertEquals(75, run.exit, run.output)
                assertTrue("free: '/d/f.bin' is open or transferring; nothing was freed. Close it and try again." in run.output, run.output)
            }
        }

    @Test
    fun `get on a mount profile asks the daemon to hydrate and writes nothing into the sync root`() =
        withFixture { f ->
            f.withStandIn(mapOf("hydration.stat" to stat(mapOf("/d/f.bin" to fileEntry("/d/f.bin"))), "hydration.hydrate" to ok)) { asked ->
                val run = f.run("get", "/d/f.bin")
                assertEquals(0, run.exit, run.output)
                val hydrate = asked.single { it.verb == "hydration.hydrate" }
                assertEquals("full", hydrate.scope)
                assertEquals("/d/f.bin", hydrate.path)
                assertFalse("Already hydrated" in run.output, run.output)
                assertTrue(Files.list(f.syncRoot).use { it.findFirst().isEmpty }, "a mount profile's sync root stays unused")
            }
        }

    @Test
    fun `get on a mount folder hydrates each file below it once and skips folders and excluded files`() =
        withFixture { f ->
            val listings =
                mapOf(
                    "/d" to listOf(fileEntry("/d/a.bin"), folderEntry("/d/s"), fileEntry("/d/x.tmp", excluded = true)),
                    "/d/s" to listOf(fileEntry("/d/s/b.bin")),
                )
            f.withStandIn(
                mapOf(
                    "hydration.stat" to stat(mapOf("/d" to folderEntry("/d"))),
                    "hydration.list" to { prefix -> """{"ok":true,"entries":[${listings[prefix].orEmpty().joinToString(",")}]}""" },
                    "hydration.hydrate" to ok,
                ),
            ) { asked ->
                val run = f.run("get", "/d")
                assertEquals(0, run.exit, run.output)
                assertEquals(listOf("/d/a.bin", "/d/s/b.bin"), asked.filter { it.verb == "hydration.hydrate" }.map { it.path }.sortedBy { it })
            }
        }

    // ── error paths ────────────────────────────────────────────────────────────────

    @Test
    fun `free and get of a path the daemon does not know say Not tracked and ask nothing else`() =
        withFixture { f ->
            f.withStandIn(mapOf("hydration.stat" to stat(emptyMap()), "hydration.hydrate" to ok, "hydration.dehydrate" to ok)) { asked ->
                for (verb in listOf("free", "get")) {
                    val run = f.run(verb, "/nope.bin")
                    assertEquals(1, run.exit, run.output)
                    assertTrue("Not tracked: /nope.bin" in run.output, run.output)
                }
                assertTrue(asked.none { it.verb == "hydration.hydrate" || it.verb == "hydration.dehydrate" }, "nothing is hydrated or freed")
            }
        }

    @Test
    fun `free of a mount folder is refused and nothing is freed`() =
        withFixture { f ->
            f.withStandIn(mapOf("hydration.stat" to stat(mapOf("/d" to folderEntry("/d"))), "hydration.dehydrate" to ok)) { asked ->
                val run = f.run("free", "/d")
                assertEquals(1, run.exit, run.output)
                assertTrue("free: '/d' is a folder" in run.output, run.output)
                assertTrue(asked.none { it.verb == "hydration.dehydrate" })
            }
        }

    @Test
    fun `a daemon that refuses the owner token is reported and nothing is freed`() =
        withFixture { f ->
            f.withStandIn(
                mapOf("hydration.stat" to stat(mapOf("/d/f.bin" to fileEntry("/d/f.bin"))), "hydration.dehydrate" to ok),
                // The read token stays good (the start probe passes); the owner token on disk is no longer the daemon's.
                afterIssue = { Files.writeString(IpcAuth.tokenFile(f.profileDir, IpcAuth.Scope.FULL), "0".repeat(64)) },
            ) { asked ->
                val run = f.run("free", "/d/f.bin")
                assertEquals(1, run.exit, run.output)
                assertTrue("refused the connection" in run.output, run.output)
                assertTrue("nothing was freed" in run.output, run.output)
                assertTrue(asked.none { it.verb == "hydration.dehydrate" })
            }
        }

    @Test
    fun `get of a folder reports the files the daemon could not hydrate and exits 1`() =
        withFixture { f ->
            f.withStandIn(
                mapOf(
                    "hydration.stat" to stat(mapOf("/d" to folderEntry("/d"))),
                    "hydration.list" to { _ -> """{"ok":true,"entries":[${fileEntry("/d/a.bin")},${fileEntry("/d/b.bin")}]}""" },
                    "hydration.hydrate" to { path -> if (path == "/d/a.bin") """{"ok":false,"error":"provider_error"}""" else """{"ok":true}""" },
                ),
            ) { asked ->
                val run = f.run("get", "/d")
                assertEquals(1, run.exit, run.output)
                assertTrue("/d/a.bin" in run.output && "provider_error" in run.output, run.output)
                assertEquals(2, asked.count { it.verb == "hydration.hydrate" }, "a failed file does not stop the others")
            }
        }

    @Test
    fun `with another unidrive process holding the profile no daemon is started and nothing is asked`() =
        withFixture { f ->
            val lock = ProcessLock(f.profileDir.resolve(".lock"))
            assertTrue(lock.tryLock(ProcessLock.Mode.SYNC))
            try {
                for (verb in listOf("free", "get")) {
                    val run = f.run(verb, "/d/f.bin")
                    assertEquals(1, run.exit, run.output)
                    assertTrue("cannot be started" in run.output, run.output)
                }
                assertFalse(Files.exists(f.socket), "no daemon was spawned")
            } finally {
                lock.unlock()
            }
        }

    // ── a real daemon ────────────────────────────────────────────────────────────────

    /** `hydration.stat` of [path] from the profile's daemon, as the reply line. */
    private fun Fixture.statOf(path: String): String =
        IpcAuthClient.connect(IpcEndpoint(socket, profileDir, name), IpcAuth.Scope.READ).use { channel ->
            channel.write(ByteBuffer.wrap(("""{"verb":"hydration.stat","path":"$path"}""" + "\n").toByteArray()))
            val reply = StringBuilder()
            val buf = ByteBuffer.allocate(8192)
            while (!reply.contains('\n')) {
                buf.clear()
                if (channel.read(buf) <= 0) break
                reply.append(String(buf.array(), 0, buf.position()))
            }
            reply.toString().substringBefore('\n')
        }

    private fun Fixture.stopDaemon() {
        val stop = cli("daemon", "stop").redirectErrorStream(true).start()
        stop.waitFor(30, TimeUnit.SECONDS)
        // A daemon that did not stop is ended, so no test leaves a process behind.
        ProcessLock(profileDir.resolve(".lock")).readHolderInfo()?.pid?.let { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
    }

    @Test
    fun `get and free on a mount profile go through the running daemon`() =
        withFixture { f ->
            Files.write(f.remote.resolve("a.bin"), BYTES)
            val daemon = f.cli("daemon", "run", "--poll-interval", "0").redirectErrorStream(true).start()
            try {
                // Its own stdout says when it is ready: the line before that is read, not slept on.
                val out = daemon.inputStream.bufferedReader()
                while (true) {
                    val line = out.readLine() ?: fail("daemon run ended before it was ready")
                    if (line.startsWith("daemon ready, pid ")) break
                }
                val get = f.run("get", "/a.bin")
                assertEquals(0, get.exit, get.output)
                assertTrue("\"hydrated\":true" in f.statOf("/a.bin"), f.statOf("/a.bin"))
                val free = f.run("free", "/a.bin")
                assertEquals(0, free.exit, free.output)
                assertTrue("\"hydrated\":false" in f.statOf("/a.bin"), f.statOf("/a.bin"))
            } finally {
                f.stopDaemon()
                daemon.destroyForcibly()
                daemon.waitFor(10, TimeUnit.SECONDS)
            }
        }

    @Test
    fun `get on a mount profile with no daemon starts it and hydrates through it`() =
        withFixture { f ->
            Files.write(f.remote.resolve("a.bin"), BYTES)
            try {
                val get = f.run("get", "/a.bin")
                assertEquals(0, get.exit, get.output)
                assertTrue("starting it" in get.output, get.output)
                assertTrue("\"hydrated\":true" in f.statOf("/a.bin"), f.statOf("/a.bin"))
            } finally {
                f.stopDaemon()
            }
        }

    private companion object {
        val BYTES = ByteArray(4096) { (it % 251).toByte() }

        fun toml(p: Path) = p.toAbsolutePath().toString().replace('\\', '/')
    }
}
