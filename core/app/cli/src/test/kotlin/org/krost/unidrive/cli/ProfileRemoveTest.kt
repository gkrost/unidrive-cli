package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.StateDatabase
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.sync.model.SyncEntry
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `profile remove`: the safe removal. Every test drives the real command line against a temp config
 * directory with no console (the JVM under Gradle has none), the way a front-end or CI calls it. The
 * daemon is a fake: a process lock held by the test, and a listening socket in a temp folder. No
 * test starts a daemon, touches the user's real config or sockets, or reads a real credential.
 */
class ProfileRemoveTest {
    private lateinit var dir: Path
    private lateinit var socketDir: Path
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    private var holder: ProcessLock? = null
    private var listener: ServerSocketChannel? = null

    /** A value that must never appear in any output of the command. */
    private val secret = "s3cr3t-marker-value"

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("profile-remove")
        socketDir = Files.createDirectories(dir.resolve("sock"))
        ProfileRemoveHooks.socketPath = { socketDir.resolve("$it.sock") }
        ProfileRemoveHooks.requestShutdown = { error("a test must set requestShutdown before it can be called") }
        ProfileRemoveHooks.stopWaitMs = 2_000
        ProfileRemoveHooks.cacheRoot = { dir.resolve("cache") }
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        writeConfig()
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        holder?.unlock()
        listener?.close()
        ProfileRemoveHooks.socketPath = { org.krost.unidrive.sync.IpcServer.defaultSocketPath(it) }
        ProfileRemoveHooks.requestShutdown = { requestDaemonShutdown(it) }
        ProfileRemoveHooks.stopWaitMs = 15_000
        ProfileRemoveHooks.cacheRoot = { org.krost.unidrive.sync.SyncEngine.defaultHydrationCacheRoot() }
        ProfileRemoveHooks.afterPendingCheck = {}
        ProfileRemoveHooks.vaultSources = { interactive -> if (interactive) PassphraseSources() else PassphraseSources(consolePresent = { false }) }
        dir.toFile().deleteRecursively()
    }

    private val configFile: Path get() = dir.resolve("config.toml")
    private val goneDir: Path get() = dir.resolve("gone")
    private val mirrorRoot: Path get() = dir.resolve("roots").resolve("gone")

    private fun toml(p: Path) = p.toString().replace('\\', '/')

    private fun writeConfig() {
        Files.writeString(
            configFile,
            """
            [general]
            default_profile = "gone"

            [providers.gone]
            type = "localfs"
            mode = "mirror"
            sync_root = "${toml(mirrorRoot)}"
            root_path = "${toml(dir.resolve("remote-gone"))}"
            password = "$secret"

            [providers.keep]
            type = "localfs"
            mode = "mirror"
            sync_root = "${toml(dir.resolve("roots").resolve("keep"))}"
            root_path = "${toml(dir.resolve("remote-keep"))}"
            """.trimIndent() + "\n",
        )
    }

    /** A profile folder with state, a credential file holding [secret], IPC tokens and a local root with a user file. */
    private fun populate() {
        Files.createDirectories(goneDir)
        writeState()
        Files.writeString(goneDir.resolve("credentials.json"), """{"refresh_token":"$secret"}""")
        Files.writeString(goneDir.resolve(IpcAuth.TOKEN_FILE), "tok-full")
        Files.writeString(goneDir.resolve(IpcAuth.READ_TOKEN_FILE), "tok-read")
        Files.createDirectories(mirrorRoot)
        Files.writeString(mirrorRoot.resolve("my-document.txt"), "precious")
    }

    /** A real, empty state.db (the removal opens it read-only, so a stand-in text file would be unreadable). */
    private fun writeState(vararg rows: Pair<String, Boolean>) {
        Files.createDirectories(goneDir)
        val db = StateDatabase(goneDir.resolve("state.db"))
        db.initialize()
        try {
            for ((path, failed) in rows) {
                db.upsertEntry(
                    SyncEntry(
                        path = path,
                        remoteId = null,
                        remoteHash = null,
                        remoteSize = 0,
                        remoteModified = null,
                        localMtime = 1L,
                        localSize = 1L,
                        isFolder = false,
                        isPinned = false,
                        isHydrated = true,
                        lastSynced = Instant.parse("2000-01-01T00:00:00Z"),
                    ),
                )
                if (failed) db.markUploadFailed(path, Instant.parse("2000-01-02T00:00:00Z"))
            }
        } finally {
            db.close()
        }
    }

    private fun run(vararg args: String): Int {
        out.reset()
        err.reset()
        val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        return code
    }

    private fun stdout(): String = out.toString(Charsets.UTF_8)

    private fun stderr(): String = err.toString(Charsets.UTF_8)

    private fun json(): JsonObject {
        val text = stdout().trim()
        assertEquals(1, text.lines().size, "stdout must be a single line of JSON, was: $text")
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun errorToken(): String {
        val r = json()
        assertFalse(r.getValue("ok").jsonPrimitive.boolean)
        return r.getValue("error").jsonPrimitive.content
    }

    private fun profiles() = SyncConfig.parseRaw(Files.readString(configFile)).providers.keys

    private fun assertNoSecret() {
        assertFalse(secret in stdout(), "stdout leaked a secret")
        assertFalse(secret in stderr(), "stderr leaked a secret")
    }

    /** The fake daemon: holds the profile's process lock in DAEMON mode, like `daemon run`. */
    private fun fakeDaemonLock() {
        Files.createDirectories(goneDir)
        holder = ProcessLock(goneDir.resolve(".lock")).also { assertTrue(it.tryLock(ProcessLock.Mode.DAEMON)) }
    }

    /** The fake daemon's socket: a listening unix socket where the profile's socket is expected. */
    private fun fakeDaemonSocket() {
        val path = socketDir.resolve("gone.sock")
        listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(UnixDomainSocketAddress.of(path)) }
    }

    private fun assertNothingRemoved() {
        assertTrue("gone" in profiles(), "the config section must still be there")
        assertTrue(Files.exists(goneDir.resolve("state.db")), "the profile folder must be untouched")
        assertTrue(Files.exists(goneDir.resolve("credentials.json")), "the credentials must be untouched")
        assertTrue(Files.exists(mirrorRoot.resolve("my-document.txt")), "the sync root must be untouched")
    }

    // ── no console ──────────────────────────────────────────────────────────

    @Test
    fun `yes and json remove a profile with no console and no prompt`() {
        assertNull(System.console(), "this test must run without a console")
        populate()

        val code = run("profile", "remove", "gone", "--yes", "--json")

        assertEquals(0, code, stderr())
        val r = json()
        assertTrue(r.getValue("ok").jsonPrimitive.boolean)
        assertEquals("gone", r.getValue("profile").jsonPrimitive.content)
        assertFalse(r.getValue("daemon_stopped").jsonPrimitive.boolean)
        assertTrue(r.getValue("was_default_profile").jsonPrimitive.boolean)
        val removed = r.getValue("removed").jsonObject
        assertTrue(removed.getValue("config_section").jsonPrimitive.boolean)
        assertTrue(removed.getValue("state_folder").jsonPrimitive.boolean)
        assertTrue(removed.getValue("credentials").jsonPrimitive.boolean)
        assertTrue(removed.getValue("ipc_tokens").jsonPrimitive.boolean)
        val kept = r.getValue("kept").jsonObject
        assertEquals(toml(mirrorRoot), kept.getValue("sync_root").jsonPrimitive.content.replace('\\', '/'))
        assertFalse(kept.getValue("state_folder").jsonPrimitive.boolean)
        assertFalse(kept.getValue("credentials").jsonPrimitive.boolean)
        assertEquals("not touched", kept.getValue("secret_store").jsonPrimitive.content)

        assertEquals(setOf("keep"), profiles(), "only the named profile goes")
        assertFalse(Files.exists(goneDir), "the profile folder goes")
        assertTrue(Files.exists(mirrorRoot.resolve("my-document.txt")), "the sync root is never deleted")
        assertNoSecret()
    }

    @Test
    fun `json without yes never prompts and removes nothing`() {
        populate()

        assertEquals(1, run("profile", "remove", "gone", "--json"))

        assertEquals("confirmation_required", errorToken())
        assertNothingRemoved()
    }

    @Test
    fun `without a console and without yes the human form refuses as before`() {
        populate()

        assertEquals(1, run("profile", "remove", "gone"))

        assertTrue("interactive terminal required" in stderr(), stderr())
        assertNothingRemoved()
    }

    @Test
    fun `the human form with yes still prints its lines`() {
        populate()

        assertEquals(0, run("profile", "remove", "gone", "-y"), stderr())

        assertTrue("Deleted: $goneDir" in stdout(), stdout())
        assertTrue("Profile 'gone' removed." in stdout(), stdout())
        assertEquals(setOf("keep"), profiles())
    }

    @Test
    fun `an unknown profile is a json refusal`() {
        assertEquals(1, run("profile", "remove", "nope", "--yes", "--json"))
        assertEquals("profile_not_found", errorToken())

        assertEquals(1, run("profile", "remove", "../gone", "--yes", "--json"))
        assertEquals("invalid_profile_name", errorToken())
    }

    // ── the refusal while a daemon holds the profile ────────────────────────

    @Test
    fun `a daemon holding the process lock refuses the removal`() {
        populate()
        fakeDaemonLock()

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("daemon_running", errorToken())
        assertNothingRemoved()
        assertNoSecret()
    }

    @Test
    fun `a socket that answers refuses the removal even without a lock`() {
        populate()
        fakeDaemonSocket()

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("daemon_running", errorToken())
        assertNothingRemoved()
    }

    @Test
    fun `the human form refuses while a daemon runs and says how to go on`() {
        populate()
        fakeDaemonLock()

        assertEquals(1, run("profile", "remove", "gone", "-y"))

        assertTrue("--stop" in stderr(), stderr())
        assertNothingRemoved()
    }

    @Test
    fun `a sync holding the lock is profile_in_use and stop does not apply`() {
        populate()
        Files.createDirectories(goneDir)
        holder = ProcessLock(goneDir.resolve(".lock")).also { assertTrue(it.tryLock(ProcessLock.Mode.SYNC)) }

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--stop", "--json"))

        assertEquals("profile_in_use", errorToken())
        assertNothingRemoved()
    }

    @Test
    fun `the check starts no daemon and creates no lock file`() {
        populate()
        fakeDaemonSocket()
        var asked = false
        ProfileRemoveHooks.requestShutdown = {
            asked = true
            true
        }

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))
        assertEquals("daemon_running", errorToken())

        assertFalse(asked, "without --stop the daemon is never asked anything")
        assertFalse(Files.exists(goneDir.resolve(".lock")), "the read-only check must not create the lock file")
    }

    // ── --stop ──────────────────────────────────────────────────────────────

    @Test
    fun `stop asks the daemon over ipc, waits, and then removes`() {
        populate()
        fakeDaemonLock()
        fakeDaemonSocket()
        var endpointName: String? = null
        ProfileRemoveHooks.requestShutdown = { endpoint ->
            endpointName = endpoint.profileName
            // The daemon's clean shutdown: it lets go of the lock and closes its socket.
            holder?.unlock()
            holder = null
            listener?.close()
            Files.deleteIfExists(endpoint.socketPath)
            true
        }

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--stop", "--json"), stderr())

        assertEquals("gone", endpointName)
        val r = json()
        assertTrue(r.getValue("ok").jsonPrimitive.boolean)
        assertTrue(r.getValue("daemon_stopped").jsonPrimitive.boolean)
        assertEquals(setOf("keep"), profiles())
        assertFalse(Files.exists(goneDir))
        assertTrue(Files.exists(mirrorRoot.resolve("my-document.txt")))
    }

    @Test
    fun `stop that the daemon does not accept fails with a token and removes nothing`() {
        populate()
        fakeDaemonLock()
        ProfileRemoveHooks.requestShutdown = { false }

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--stop", "--json"))

        assertEquals("daemon_stop_failed", errorToken())
        assertNothingRemoved()
    }

    @Test
    fun `stop that the daemon accepts but never completes gives up after the bounded wait`() {
        populate()
        fakeDaemonLock()
        ProfileRemoveHooks.requestShutdown = { true }
        ProfileRemoveHooks.stopWaitMs = 300

        val started = System.currentTimeMillis()
        assertEquals(1, run("profile", "remove", "gone", "--yes", "--stop", "--json"))

        assertTrue(System.currentTimeMillis() - started < 10_000, "the wait is bounded")
        assertEquals("daemon_stop_failed", errorToken())
        assertNothingRemoved()
    }

    @Test
    fun `stop with no daemon running asks nobody`() {
        populate()
        ProfileRemoveHooks.requestShutdown = { error("there is no daemon to ask") }

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--stop", "--json"), stderr())

        assertFalse(json().getValue("daemon_stopped").jsonPrimitive.boolean)
        assertEquals(setOf("keep"), profiles())
    }

    // ── what is removed and what is kept ────────────────────────────────────

    @Test
    fun `the ipc token files and the socket go with the profile`() {
        populate()
        val socket = socketDir.resolve("gone.sock")
        Files.writeString(socket, "stale")
        Files.writeString(socketDir.resolve("gone.sock.meta"), "gone\n")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        val removed = json().getValue("removed").jsonObject
        assertTrue(removed.getValue("ipc_tokens").jsonPrimitive.boolean)
        assertTrue(removed.getValue("socket").jsonPrimitive.boolean)
        assertFalse(Files.exists(socket))
        assertFalse(Files.exists(socketDir.resolve("gone.sock.meta")))
        assertFalse(Files.exists(goneDir.resolve(IpcAuth.TOKEN_FILE)))
    }

    @Test
    fun `keep-data keeps the folder and the credentials but still drops the ipc tokens`() {
        populate()

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--keep-data", "--json"), stderr())

        val r = json()
        val removed = r.getValue("removed").jsonObject
        assertTrue(removed.getValue("config_section").jsonPrimitive.boolean)
        assertFalse(removed.getValue("state_folder").jsonPrimitive.boolean)
        assertFalse(removed.getValue("credentials").jsonPrimitive.boolean)
        assertTrue(removed.getValue("ipc_tokens").jsonPrimitive.boolean)
        val kept = r.getValue("kept").jsonObject
        assertTrue(kept.getValue("state_folder").jsonPrimitive.boolean)
        assertTrue(kept.getValue("credentials").jsonPrimitive.boolean)
        assertEquals(setOf("keep"), profiles())
        assertTrue(Files.exists(goneDir.resolve("state.db")))
        assertTrue(Files.exists(goneDir.resolve("credentials.json")))
        assertFalse(Files.exists(goneDir.resolve(IpcAuth.TOKEN_FILE)))
        assertNoSecret()
    }

    @Test
    fun `a mount root inside the profile folder survives, everything else of the folder goes`() {
        // A mount profile keeps its root under the profile folder; the files there may be uploads not yet sent.
        val mountRoot = goneDir.resolve("sync-root")
        Files.writeString(
            configFile,
            """
            [general]
            default_profile = "keep"

            [providers.gone]
            type = "localfs"
            mode = "mount"
            sync_root = "${toml(mountRoot)}"
            root_path = "${toml(dir.resolve("remote-gone"))}"

            [providers.keep]
            type = "localfs"
            mode = "mirror"
            sync_root = "${toml(dir.resolve("roots").resolve("keep"))}"
            root_path = "${toml(dir.resolve("remote-keep"))}"
            """.trimIndent() + "\n",
        )
        Files.createDirectories(mountRoot.resolve("sub"))
        Files.writeString(mountRoot.resolve("sub").resolve("pending-upload.bin"), "bytes")
        writeState()
        Files.writeString(goneDir.resolve("token.json"), """{"access_token":"$secret"}""")
        Files.createDirectories(goneDir.resolve("journal"))
        Files.writeString(goneDir.resolve("journal").resolve("failures.jsonl"), "x")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        val r = json()
        assertEquals(toml(mountRoot), r.getValue("kept").jsonObject.getValue("sync_root").jsonPrimitive.content.replace('\\', '/'))
        assertTrue(r.getValue("kept").jsonObject.getValue("state_folder").jsonPrimitive.boolean, "the folder stays because it holds the root")
        assertTrue(Files.exists(mountRoot.resolve("sub").resolve("pending-upload.bin")), "the mount root is never deleted")
        assertFalse(Files.exists(goneDir.resolve("state.db")))
        assertFalse(Files.exists(goneDir.resolve("token.json")))
        assertFalse(Files.exists(goneDir.resolve("journal")))
        assertFalse(Files.exists(goneDir.resolve(".lock")))
        assertEquals(setOf("keep"), profiles())
        assertNoSecret()
    }

    // ── the protected root is the one the engine resolves (#749 finding 11) ──

    /** A config where `gone` takes its local root from [goneSyncRoot] (a raw TOML value, or none) and [generalSyncRoot]. */
    private fun writeRootConfig(
        goneSyncRoot: String?,
        generalSyncRoot: String? = null,
    ) {
        Files.writeString(
            configFile,
            buildString {
                append("[general]\ndefault_profile = \"keep\"\n")
                if (generalSyncRoot != null) append("sync_root = \"$generalSyncRoot\"\n")
                append("\n[providers.gone]\ntype = \"localfs\"\nmode = \"mirror\"\n")
                if (goneSyncRoot != null) append("sync_root = \"$goneSyncRoot\"\n")
                append("root_path = \"${toml(dir.resolve("remote-gone"))}\"\n")
                append("\n[providers.keep]\ntype = \"localfs\"\nmode = \"mirror\"\n")
                append("sync_root = \"${toml(dir.resolve("roots").resolve("keep"))}\"\n")
                append("root_path = \"${toml(dir.resolve("remote-keep"))}\"\n")
            },
        )
    }

    @Test
    fun `a sync root inherited from general that lies inside the profile folder survives`() {
        val inherited = goneDir.resolve("data")
        writeRootConfig(goneSyncRoot = null, generalSyncRoot = toml(inherited))
        writeState()
        Files.createDirectories(inherited)
        Files.writeString(inherited.resolve("my-document.txt"), "precious")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertTrue(Files.exists(inherited.resolve("my-document.txt")), "the inherited sync root is never deleted")
        assertFalse(Files.exists(goneDir.resolve("state.db")))
        assertEquals(toml(inherited), json().getValue("kept").jsonObject.getValue("sync_root").jsonPrimitive.content.replace('\\', '/'))
    }

    @Test
    fun `a tilde sync root is protected and reported at the home folder path the engine uses`() {
        // Nothing under the home folder is created or touched: only the reported (and protected) path is checked.
        val leaf = "unidrive-test-never-created-${System.nanoTime()}"
        writeRootConfig(goneSyncRoot = "~/$leaf")
        writeState()
        val home = System.getenv("HOME") ?: System.getProperty("user.home")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertEquals(
            Path.of(home, leaf).toAbsolutePath().normalize().toString(),
            json().getValue("kept").jsonObject.getValue("sync_root").jsonPrimitive.content,
        )
        assertFalse(Files.exists(Path.of(home, leaf)))
    }

    @Test
    fun `a profile of an unknown type still protects the root it inherits from general`() {
        val inherited = goneDir.resolve("data")
        writeRootConfig(goneSyncRoot = null, generalSyncRoot = toml(inherited))
        Files.writeString(configFile, Files.readString(configFile).replaceFirst("type = \"localfs\"", "type = \"no-such-type\""))
        writeState()
        Files.createDirectories(inherited)
        Files.writeString(inherited.resolve("my-document.txt"), "precious")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertTrue(Files.exists(inherited.resolve("my-document.txt")), "the root of an unknown-type profile is never deleted")
        assertFalse(Files.exists(goneDir.resolve("state.db")))
    }

    @Test
    fun `a sync root spelled through a link and a trailing separator still protects the folder it names`() {
        val alias = dir.resolve("alias")
        Files.createDirectories(goneDir)
        val made = runCatching { Files.createSymbolicLink(alias, goneDir) }
        assumeTrue("symbolic links are not available here", made.isSuccess)
        val data = goneDir.resolve("data")
        writeRootConfig(goneSyncRoot = toml(alias.resolve("data")) + "/")
        writeState()
        Files.createDirectories(data)
        Files.writeString(data.resolve("my-document.txt"), "precious")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertTrue(Files.exists(data.resolve("my-document.txt")), "the root reached through a link is never deleted")
        assertFalse(Files.exists(goneDir.resolve("state.db")))
    }

    @Test
    fun `on windows a sync root spelled in other letter case still protects the folder`() {
        assumeTrue("letter case only folds on Windows", System.getProperty("os.name").startsWith("Windows"))
        val data = goneDir.resolve("data")
        writeRootConfig(goneSyncRoot = toml(data).uppercase())
        writeState()
        Files.createDirectories(data)
        Files.writeString(data.resolve("my-document.txt"), "precious")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertTrue(Files.exists(data.resolve("my-document.txt")), "the root in other letter case is never deleted")
    }

    // ── the vault entry goes with the profile (#749 finding 7) ───────────────

    private val vaultPass = "vault-pass-123"

    private val vault get() = org.krost.unidrive.sync.Vault(dir.resolve("vault.enc"))

    /** A vault holding an entry for `gone` (carrying [secret]) and one for `keep`. */
    private fun writeVault() {
        vault.write(vaultPass.toCharArray(), mapOf("gone" to mapOf("password" to secret), "keep" to mapOf("password" to "keep-pass")))
    }

    /** The passphrase sources the removal sees: [env] answers the vault variable; a console is never there. */
    private fun vaultSources(env: String?) {
        ProfileRemoveHooks.vaultSources = { interactive ->
            assertFalse(interactive, "the json form must never be offered a console")
            PassphraseSources(
                env = { if (it == org.krost.unidrive.io.VAULT_PASSPHRASE_ENV) env else null },
                consolePresent = { false },
                consoleRead = { error("the removal must never prompt here") },
            )
        }
    }

    @Test
    fun `the vault entry of the removed profile is dropped and the other entries stay`() {
        populate()
        writeVault()
        vaultSources(vaultPass)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        val r = json()
        assertTrue(r.getValue("removed").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        assertFalse(r.getValue("kept").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        assertEquals(mapOf("keep" to mapOf("password" to "keep-pass")), vault.read(vaultPass.toCharArray()))
        assertNoSecret()
    }

    @Test
    fun `keep-data drops the vault entry too, like the config section it came from`() {
        populate()
        writeVault()
        vaultSources(vaultPass)

        assertEquals(0, run("profile", "remove", "gone", "--keep-data", "--yes", "--json"), stderr())

        assertTrue(json().getValue("removed").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        assertEquals(setOf("keep"), vault.read(vaultPass.toCharArray()).keys)
    }

    @Test
    fun `a locked vault in json mode never prompts and reports the entry as kept with the way to drop it`() {
        populate()
        writeVault()
        vaultSources(null)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        val r = json()
        assertFalse(r.getValue("removed").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        assertTrue(r.getValue("kept").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        val warning = r.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }.single { it.startsWith("vault: ") }
        assertTrue("unidrive vault forget gone" in warning, warning)
        assertEquals(setOf("gone", "keep"), vault.read(vaultPass.toCharArray()).keys, "a locked vault is not touched")
        assertEquals(setOf("keep"), profiles(), "the rest of the removal still happens")
        assertNoSecret()
    }

    @Test
    fun `a wrong vault passphrase keeps the entry and says so`() {
        populate()
        writeVault()
        vaultSources("wrong-pass-999")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        val r = json()
        assertTrue(r.getValue("kept").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        val warning = r.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }.single { it.startsWith("vault: ") }
        assertTrue("wrong vault passphrase" in warning, warning)
        assertEquals(setOf("gone", "keep"), vault.read(vaultPass.toCharArray()).keys)
        assertNoSecret()
    }

    @Test
    fun `a damaged vault keeps the entry, says so, and the removal still completes`() {
        populate()
        Files.writeString(dir.resolve("vault.enc"), "short")
        vaultSources(vaultPass)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        val r = json()
        assertTrue(r.getValue("kept").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        val warning = r.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }.single { it.startsWith("vault: ") }
        assertTrue("the vault is damaged" in warning, warning)
        assertEquals("short", Files.readString(dir.resolve("vault.enc")), "a damaged vault is not touched")
        assertEquals(setOf("keep"), profiles())
    }

    // #1386: the entry is gone from the vault even when the stale sealing marker beside it cannot be removed.
    @Test
    fun `a vault entry dropped beside a stale sealing marker is reported removed with a warning, not kept`() {
        populate()
        writeVault()
        Files.createDirectory(dir.resolve("vault.enc.sealing"))
        Files.writeString(dir.resolve("vault.enc.sealing").resolve("occupant"), "x")
        vaultSources(vaultPass)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        val r = json()
        assertTrue(r.getValue("removed").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        assertFalse(r.getValue("kept").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        val warning = r.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }.single { it.startsWith("vault: ") }
        assertTrue("sealing marker" in warning && "vault forget" !in warning, warning)
        assertEquals(setOf("keep"), vault.read(vaultPass.toCharArray()).keys)
    }

    @Test
    fun `without a vault nothing about a vault is reported or created`() {
        populate()
        vaultSources(vaultPass)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        val r = json()
        assertFalse(r.getValue("removed").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        assertFalse(r.getValue("kept").jsonObject.getValue("vault_entry").jsonPrimitive.boolean)
        assertFalse(Files.exists(dir.resolve("vault.enc")))
    }

    @Test
    fun `the human form says the vault entry was dropped`() {
        populate()
        writeVault()
        ProfileRemoveHooks.vaultSources = { _ ->
            PassphraseSources(env = { if (it == org.krost.unidrive.io.VAULT_PASSPHRASE_ENV) vaultPass else null }, consolePresent = { false })
        }

        assertEquals(0, run("profile", "remove", "gone", "-y"), stderr())

        assertTrue("Vault entry of profile 'gone' removed." in stdout(), stdout())
        assertEquals(setOf("keep"), vault.read(vaultPass.toCharArray()).keys)
    }

    // ── links and junctions are leaves ──────────────────────────────────────

    /** A folder outside the profile with a file in it, which no removal may touch. */
    private fun outsideFolder(): Path {
        val outside = Files.createDirectories(dir.resolve("outside"))
        Files.writeString(outside.resolve("must-survive.txt"), "keep me")
        return outside
    }

    @Test
    fun `a junction in the profile folder is removed as an entry and its target is left alone`() {
        assumeTrue("junctions (mklink /J) exist only on Windows", System.getProperty("os.name").lowercase().contains("win"))
        populate()
        val outside = outsideFolder()
        val junction = goneDir.resolve("linked")
        val made = ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), outside.toString()).redirectErrorStream(true).start()
        val output = made.inputStream.readBytes().toString(Charsets.UTF_8)
        assumeTrue("mklink /J is not available here: $output", made.waitFor() == 0 && Files.exists(junction))

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertFalse(Files.exists(junction, java.nio.file.LinkOption.NOFOLLOW_LINKS), "the junction itself goes")
        assertTrue(Files.exists(outside.resolve("must-survive.txt")), "what the junction points to is never touched")
        assertFalse(Files.exists(goneDir), "the profile folder goes")
        assertEquals(setOf("keep"), profiles())
    }

    @Test
    fun `a symbolic link in the profile folder is removed as an entry and its target is left alone`() {
        populate()
        val outside = outsideFolder()
        val link = goneDir.resolve("linked")
        val made = runCatching { Files.createSymbolicLink(link, outside) }
        assumeTrue("symbolic links are not available here", made.isSuccess)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertFalse(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(outside.resolve("must-survive.txt")))
        assertFalse(Files.exists(goneDir))
    }

    // ── no secret in any output ─────────────────────────────────────────────

    @Test
    fun `no output of any path carries a secret from the config or the credentials`() {
        populate()
        fakeDaemonLock()

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))
        assertTrue(stdout().contains("daemon_running"), stdout())
        assertNoSecret()
        assertEquals(1, run("profile", "remove", "gone", "-y"))
        assertTrue(stderr().isNotBlank())
        assertNoSecret()

        holder?.unlock()
        holder = null
        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())
        assertTrue(stdout().contains("\"ok\":true"), stdout())
        assertNoSecret()
    }

    @Test
    fun `an unparsable config is a token that does not quote the file`() {
        Files.writeString(configFile, "[providers.gone\npassword = \"$secret\"\n")

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertNoSecret()
        assertEquals("config_invalid", errorToken())
    }

    // ── uploads still on their way ──────────────────────────────────────────

    @Test
    fun `uploads on their way refuse a stopped profile with both counts`() {
        populate()
        writeState("/a.txt" to false, "/b.txt" to false, "/c.txt" to true)

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("uploads_pending", errorToken())
        assertEquals(3, json().getValue("pending").jsonPrimitive.int)
        assertEquals(1, json().getValue("failed").jsonPrimitive.int)
        assertNothingRemoved()
    }

    @Test
    fun `only pending uploads refuse`() {
        populate()
        writeState("/a.txt" to false)

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("uploads_pending", errorToken())
        assertEquals(1, json().getValue("pending").jsonPrimitive.int)
        assertEquals(0, json().getValue("failed").jsonPrimitive.int)
        assertNothingRemoved()
    }

    @Test
    fun `failed uploads alone do not block the removal`() {
        populate()
        writeState("/a.txt" to true, "/b.txt" to true)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertTrue(json().getValue("ok").jsonPrimitive.boolean)
        assertFalse("gone" in profiles())
    }

    @Test
    fun `force-pending removes a profile with uploads on their way`() {
        populate()
        writeState("/a.txt" to false, "/c.txt" to true)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json", "--force-pending"), stderr())

        assertTrue(json().getValue("ok").jsonPrimitive.boolean)
        assertFalse("gone" in profiles())
        assertFalse(Files.exists(goneDir))
    }

    @Test
    fun `the human form names the counts and the override`() {
        populate()
        writeState("/a.txt" to false)

        assertEquals(1, run("profile", "remove", "gone", "--yes"))

        assertTrue("--force-pending" in stderr(), stderr())
        assertTrue("1 pending" in stderr(), stderr())
        assertNothingRemoved()
    }

    @Test
    fun `a state db that cannot be read is refused`() {
        populate()
        Files.writeString(goneDir.resolve("state.db"), "this is not a database, and it is long enough to be read as one header")

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("state_unreadable", errorToken())
        assertNothingRemoved()
    }

    @Test
    fun `a profile without a state db has nothing pending`() {
        populate()
        Files.delete(goneDir.resolve("state.db"))

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertFalse("gone" in profiles())
    }

    @Test
    fun `the pending check reads the state db read-only`() {
        populate()
        writeState("/a.txt" to false)
        val db = goneDir.resolve("state.db")
        val before = Files.readAllBytes(db)

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("uploads_pending", errorToken())
        assertTrue(before.contentEquals(Files.readAllBytes(db)), "state.db must be byte-identical")
        // A read-only open of a WAL file leaves an empty -wal (and the -shm index) behind: SQLite's, and no write.
        val wal = goneDir.resolve("state.db-wal")
        assertTrue(!Files.exists(wal) || Files.size(wal) == 0L, "nothing may be written to the WAL")
        assertFalse(Files.exists(goneDir.resolve("state.db-journal")), "no journal may appear")
    }

    @Test
    fun `a running daemon is still refused as before, pending or not`() {
        populate()
        writeState("/a.txt" to false)
        fakeDaemonLock()

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("daemon_running", errorToken())
    }

    // ── what counts as pending (#86) ────────────────────────────────────────

    private fun makeMount() {
        Files.writeString(configFile, Files.readString(configFile).replaceFirst("mode = \"mirror\"", "mode = \"mount\""))
    }

    /** The hydration cache folder of the profile, where a mount profile's rows keep their bytes. */
    private fun cacheDir(): Path = org.krost.unidrive.sync.SyncEngine.hydrationCacheRoot(dir.resolve("cache"), "gone")

    private fun cacheFile(path: String) {
        val file = cacheDir().resolve(path.trimStart('/'))
        Files.createDirectories(file.parent)
        Files.writeString(file, "bytes")
    }

    private fun pendingPathsLeft(): List<String> {
        val db = StateDatabase(goneDir.resolve("state.db"), readOnly = true)
        db.initialize()
        try {
            return db.pendingUploadRows().map { it.path }.sorted()
        } finally {
            db.close()
        }
    }

    @Test
    fun `rows the ignore rules keep local do not refuse a mount profile`() {
        makeMount()
        populate()
        writeState("/Thumbs.db" to false, "/movie.mkv.part" to false)
        cacheFile("/Thumbs.db")
        cacheFile("/movie.mkv.part")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertFalse("gone" in profiles())
    }

    @Test
    fun `a row whose file is gone does not refuse and is dropped`() {
        makeMount()
        populate()
        writeState("/vanished.txt" to false, "/keep.txt" to false)
        cacheFile("/keep.txt")

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("uploads_pending", errorToken())
        assertEquals(1, json().getValue("pending").jsonPrimitive.int, "the dead row is not counted")
        // The refusal happens before the profile lock is taken, so it deletes nothing (review of #89, P1).
        assertEquals(listOf("/keep.txt", "/vanished.txt"), pendingPathsLeft())
    }

    @Test
    fun `a row whose file is gone is dropped once the removal holds the profile lock`() {
        makeMount()
        populate()
        writeState("/vanished.txt" to false)
        cacheFile("/other.txt") // the cache folder exists, so /vanished.txt is judged gone

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--keep-data", "--json"), stderr())

        assertEquals(emptyList(), pendingPathsLeft(), "the dead row left state.db, which --keep-data keeps")
    }

    @Test
    fun `a daemon that starts after the check keeps the row of the file it just wrote`() {
        makeMount()
        populate()
        writeState("/vanished.txt" to false)
        cacheFile("/other.txt") // the cache folder exists, so /vanished.txt is judged gone
        // Between the pending check and the profile lock a daemon starts and writes the file of the row (review of #89, P1): the row is
        // a new pending upload now, and the removal must neither drop it nor go on.
        ProfileRemoveHooks.afterPendingCheck = {
            cacheFile("/vanished.txt")
            fakeDaemonLock()
        }

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals(listOf("/vanished.txt"), pendingPathsLeft(), "the row of a file that came back is not dropped")
        assertNothingRemoved()
    }

    @Test
    fun `a pending row outside the standing sync scope does not refuse a mount profile`() {
        makeMount()
        Files.writeString(configFile, Files.readString(configFile).replaceFirst("mode = \"mount\"", "mode = \"mount\"\nsync_path = [\"/docs\"]"))
        populate()
        writeState("/docs/in.txt" to false, "/other/out.txt" to false)
        cacheFile("/docs/in.txt")
        cacheFile("/other/out.txt") // the daemon keeps it local: outside the scope it never uploads

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("uploads_pending", errorToken())
        val r = json()
        assertEquals(1, r.getValue("pending").jsonPrimitive.int, "only the row inside the scope waits")
        assertEquals(listOf("/docs/in.txt"), r.getValue("paths").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `the refusal names the first paths of the waiting rows`() {
        makeMount()
        populate()
        writeState("/b.txt" to false, "/a.txt" to false, "/Thumbs.db" to false)
        for (p in listOf("/a.txt", "/b.txt", "/Thumbs.db")) cacheFile(p)

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("uploads_pending", errorToken())
        val r = json()
        assertEquals(2, r.getValue("pending").jsonPrimitive.int, "the ignored row is not counted")
        assertEquals(listOf("/a.txt", "/b.txt"), r.getValue("paths").jsonArray.map { it.jsonPrimitive.content })
        assertTrue(r.containsKey("failed"), "the keys clients parse stay")
    }

    @Test
    fun `no row is judged gone while the cache folder is absent`() {
        makeMount()
        populate()
        writeState("/a.txt" to false)
        // No cache folder at all (moved, wiped, another cache root): that says nothing about the files.

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("uploads_pending", errorToken())
        assertEquals(listOf("/a.txt"), pendingPathsLeft())
    }

    @Test
    fun `a mirror profile counts every row as before`() {
        populate()
        // A mirror profile's bytes live in the sync root, which the next sync settles: no cache copy is looked for.
        writeState("/a.txt" to false, "/vanished.txt" to false)
        Files.createDirectories(cacheDir())

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        assertEquals("uploads_pending", errorToken())
        assertEquals(2, json().getValue("pending").jsonPrimitive.int)
        assertEquals(listOf("/a.txt", "/vanished.txt"), pendingPathsLeft())
    }

    @Test
    fun `a row with a real remote id is never dropped`() {
        makeMount()
        populate()
        writeState("/a.txt" to false)
        cacheFile("/a.txt")
        val db = StateDatabase(goneDir.resolve("state.db"))
        db.initialize()
        try {
            db.upsertEntry(
                SyncEntry(
                    path = "/uploaded.txt", remoteId = "real-id", remoteHash = null, remoteSize = 1, remoteModified = null,
                    localMtime = 1L, localSize = 1L, isFolder = false, isPinned = false, isHydrated = true,
                    lastSynced = Instant.parse("2000-01-01T00:00:00Z"),
                ),
            )
        } finally {
            db.close()
        }

        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))

        val check = StateDatabase(goneDir.resolve("state.db"), readOnly = true)
        check.initialize()
        try {
            assertTrue(check.getEntry("/uploaded.txt") != null, "a row the cloud knows is not ours to drop")
        } finally {
            check.close()
        }
    }

    // ── caches and default_profile (item #749-7 of the audit follow-up issue) ───

    private val hydrationDir: Path get() = dir.resolve("cache/unidrive/hydration/gone")
    private val ignoreRulesDir: Path get() = dir.resolve("cache/unidrive/ignore-rules/gone")

    private fun populateCaches() {
        Files.createDirectories(hydrationDir.resolve("sub"))
        Files.writeString(hydrationDir.resolve("sub/file.bin"), "cached")
        Files.createDirectories(ignoreRulesDir)
        Files.writeString(ignoreRulesDir.resolve(".unidriveignore"), "*.tmp")
    }

    private fun profilesConfig(
        default: String?,
        vararg names: String,
    ) {
        val general = if (default != null) "[general]\ndefault_profile = \"$default\"\n\n" else "[general]\n\n"
        val sections =
            names.joinToString("\n") {
                "[providers.$it]\ntype = \"localfs\"\nmode = \"mirror\"\n" +
                    "sync_root = \"${toml(dir.resolve("roots").resolve(it))}\"\nroot_path = \"${toml(dir.resolve("remote-$it"))}\"\n"
            }
        Files.writeString(configFile, general + sections)
    }

    private fun defaultProfile() = SyncConfig.parseRaw(Files.readString(configFile)).general.default_profile

    @Test
    fun `profile remove --keep-data does not report a kept account name as credentials`() {
        populate()
        Files.delete(goneDir.resolve("credentials.json")) // a profile signed out with its state kept
        org.krost.unidrive.AccountName.write(goneDir, "ada@example.test")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json", "--keep-data"), stderr())

        assertFalse(json().getValue("kept").jsonObject.getValue("credentials").jsonPrimitive.boolean)
        assertEquals("ada@example.test", org.krost.unidrive.AccountName.read(goneDir), "the name stays with the kept state")
    }

    @Test
    fun `profile remove does not report a kept account name as removed credentials`() {
        populate()
        Files.delete(goneDir.resolve("credentials.json"))
        org.krost.unidrive.AccountName.write(goneDir, "ada@example.test")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertFalse(json().getValue("removed").jsonObject.getValue("credentials").jsonPrimitive.boolean)
    }

    @Test
    fun `profile remove deletes the stored account name with the profile`() {
        populate()
        org.krost.unidrive.AccountName.write(goneDir, "ada@example.test")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertFalse(Files.exists(goneDir.resolve(org.krost.unidrive.AccountName.FILE_NAME)), "the name goes with the profile")
    }

    @Test
    fun `profile remove deletes the profile's hydration and ignore-rules caches`() {
        populate()
        populateCaches()

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertFalse(Files.exists(hydrationDir), "the hydration cache goes")
        assertFalse(Files.exists(ignoreRulesDir), "the ignore-rules cache goes")
    }

    @Test
    fun `profile remove keeps a hydration cache that holds never-uploaded edits and prints its path`() {
        populate()
        writeState("/a.txt" to false)
        populateCaches()

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--force-pending"), stderr())

        assertTrue(Files.exists(hydrationDir.resolve("sub/file.bin")), "the cache with unsent edits stays")
        assertTrue(hydrationDir.toString() in stdout(), stdout())
    }

    @Test
    fun `a kept hydration cache keeps the ignore-rules cache too and prints both paths`() {
        populate()
        writeState("/a.txt" to false)
        populateCaches()

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--force-pending"), stderr())

        assertTrue(Files.exists(ignoreRulesDir.resolve(".unidriveignore")), "the ignore-rules cache stays too")
        assertTrue(hydrationDir.toString() in stdout(), stdout())
        assertTrue(ignoreRulesDir.toString() in stdout(), stdout())
    }

    @Test
    fun `the json result names both kept cache paths`() {
        populate()
        writeState("/a.txt" to false)
        populateCaches()

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json", "--force-pending"), stderr())

        val kept = json().getValue("kept").jsonObject
        assertEquals(hydrationDir.toString(), kept.getValue("hydration_cache").jsonPrimitive.content)
        assertEquals(ignoreRulesDir.toString(), kept.getValue("ignore_rules_cache").jsonPrimitive.content)
    }

    @Test
    fun `profile remove --keep-data keeps the hydration and ignore-rules caches`() {
        populate()
        populateCaches()

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json", "--keep-data"), stderr())

        assertTrue(Files.exists(hydrationDir.resolve("sub/file.bin")), "the hydration cache stays with the kept state")
        assertTrue(Files.exists(ignoreRulesDir.resolve(".unidriveignore")), "the ignore-rules cache stays")
        val kept = json().getValue("kept").jsonObject
        assertEquals(hydrationDir.toString(), kept.getValue("hydration_cache").jsonPrimitive.content)
        assertEquals(ignoreRulesDir.toString(), kept.getValue("ignore_rules_cache").jsonPrimitive.content)
    }

    @Test
    fun `a kept cache report names only folders that exist`() {
        populate()
        writeState("/a.txt" to false)
        Files.createDirectories(ignoreRulesDir)
        Files.writeString(ignoreRulesDir.resolve(".unidriveignore"), "*.tmp")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json", "--force-pending"), stderr())

        val kept = json().getValue("kept").jsonObject
        assertTrue(kept.getValue("hydration_cache") is kotlinx.serialization.json.JsonNull, "no hydration cache existed")
        assertEquals(ignoreRulesDir.toString(), kept.getValue("ignore_rules_cache").jsonPrimitive.content)
    }

    @Test
    fun `removing the default profile with exactly one profile left makes that one the default`() {
        populate()
        assertEquals("gone", defaultProfile())

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertEquals("keep", defaultProfile())
    }

    @Test
    fun `removing the default profile with several left clears default_profile`() {
        populate()
        profilesConfig("gone", "gone", "keep", "other")

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertNull(defaultProfile())
        assertEquals(setOf("keep", "other"), profiles())
    }

    @Test
    fun `removing a non-default profile leaves default_profile unchanged`() {
        profilesConfig("gone", "gone", "keep")

        assertEquals(0, run("profile", "remove", "keep", "--yes", "--json"), stderr())

        assertEquals("gone", defaultProfile())
    }

    @Test
    fun `cache deletion never follows a symlink out of the cache root`() {
        populate()
        populateCaches()
        val outside = Files.createDirectories(dir.resolve("outside"))
        Files.writeString(outside.resolve("precious.txt"), "keep me")
        val made = runCatching { Files.createSymbolicLink(hydrationDir.resolve("escape"), outside) }
        assumeTrue("symbolic links are not available here", made.isSuccess)

        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), stderr())

        assertTrue(Files.exists(outside.resolve("precious.txt")), "what the link points to is never deleted")
        assertFalse(Files.exists(hydrationDir), "the cache itself goes")
    }
}
