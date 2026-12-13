package org.krost.unidrive.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.krost.unidrive.sync.IpcAuth
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.Vault
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #1494 (follow-up of #1386): `vault internxt-password-set` / `-clear` while a daemon holds the profile go to that daemon
 * over IPC. When the daemon's vault write committed but its stale sealing marker stayed, the reply says so
 * (`stale_marker: true`), and the command reports it the way the local route does: a success with the warning on stderr
 * (human form) or in `warnings[]` (`--json`). The daemon here is a fake one that answers canned lines on a real,
 * authenticated socket in a temp folder; no real daemon, vault, socket folder or account is involved.
 */
class VaultInternxtPasswordDaemonRouteTest {
    private lateinit var dir: Path
    private val originalOut = System.out
    private val originalErr = System.err
    private val originalIn: java.io.InputStream = System.`in`
    private val pass = "daemon-route-pass-123"

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("vault-daemon-route")
        LogoutHooks.socketPath = { dir.resolve("no-daemon").resolve("$it.sock") }
        Vault(dir.resolve("vault.enc")).init(pass.toCharArray())
        Files.writeString(dir.resolve("config.toml"), "[general]\ndefault_profile = \"work\"\n\n[providers.work]\ntype = \"internxt\"\nmode = \"mount\"\n")
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        System.setIn(originalIn)
        LogoutHooks.socketPath = { IpcServer.defaultSocketPath(it) }
        dir.toFile().deleteRecursively()
    }

    /** A fake daemon of `work`: it holds the profile lock in DAEMON mode and answers [answers] on a real authenticated socket. */
    private inner class FakeDaemon(
        answers: Map<String, String>,
    ) : AutoCloseable {
        private val profileDir: Path = Files.createDirectories(dir.resolve("work"))
        private val socketDir: Path = TestScratch.directory("vault-daemon")
        private val lock = ProcessLock(profileDir.resolve(".lock")).also { assertTrue(it.tryLock(ProcessLock.Mode.DAEMON)) }
        private val scope = CoroutineScope(Dispatchers.IO)
        private val server: IpcServer

        init {
            val socket = socketDir.resolve("work.sock")
            LogoutHooks.socketPath = { socket }
            server = IpcServer(socket, auth = IpcAuth.issue(profileDir, "work", "test"))
            for ((verb, answer) in answers) server.registerHandler(verb) { _, _ -> answer }
            server.start(scope)
        }

        override fun close() {
            server.close()
            scope.coroutineContext[Job]?.cancel()
            lock.unlock()
            socketDir.toFile().deleteRecursively()
        }
    }

    private fun run(
        vararg args: String,
        stdin: String,
    ): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        System.setIn(ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)))
        val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private val setArgs = arrayOf("vault", "internxt-password-set", "--profile", "work", "--passphrase-stdin", "--email-stdin", "--password-stdin")
    private val setStdin = "$pass\nuser@example.invalid\ndaemon-route-pw\n"
    private val clearArgs = arrayOf("vault", "internxt-password-clear", "--profile", "work", "--passphrase-stdin")
    private val clearStdin = "$pass\n"

    private fun reply(run: Triple<Int, String, String>): JsonObject {
        assertEquals(0, run.first, "stdout ${run.second} stderr ${run.third.take(300)}")
        return Json.parseToJsonElement(run.second.trim()).jsonObject
    }

    private fun warnings(reply: JsonObject): List<String> = reply["warnings"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    @Test
    fun `set through the daemon whose marker stayed reports the warning in json`() {
        FakeDaemon(mapOf(VaultRpcHandler.INTERNXT_PASSWORD_SET to """{"ok":true,"stale_marker":true}""")).use {
            val r = reply(run(*setArgs, "--json", stdin = setStdin))
            assertTrue(r.getValue("ok").jsonPrimitive.boolean)
            assertTrue(warnings(r).any { "sealing marker" in it }, "the stale marker is a warnings entry: $r")
        }
    }

    @Test
    fun `set through the daemon whose marker stayed warns on stderr in the human form`() {
        FakeDaemon(mapOf(VaultRpcHandler.INTERNXT_PASSWORD_SET to """{"ok":true,"stale_marker":true}""")).use {
            val (code, out, err) = run(*setArgs, stdin = setStdin)
            assertEquals(0, code, "stdout $out stderr ${err.take(300)}")
            assertTrue(err.lines().any { it.startsWith("Warning:") && "sealing marker" in it }, "the warning goes to stderr: $err")
            assertFalse(out.contains("Warning"), "the report alone goes to stdout: $out")
        }
    }

    @Test
    fun `clear through the daemon whose marker stayed reports the warning in both forms`() {
        FakeDaemon(mapOf(VaultRpcHandler.INTERNXT_PASSWORD_CLEAR to """{"ok":true,"removed":true,"stale_marker":true}""")).use {
            val r = reply(run(*clearArgs, "--json", stdin = clearStdin))
            assertTrue(r.getValue("removed").jsonPrimitive.boolean)
            assertTrue(warnings(r).any { "sealing marker" in it }, "json: $r")
            val (code, _, err) = run(*clearArgs, stdin = clearStdin)
            assertEquals(0, code, err.take(300))
            assertTrue(err.lines().any { it.startsWith("Warning:") && "sealing marker" in it }, "human: $err")
        }
    }

    @Test
    fun `a daemon reply without the marker member adds no warning`() {
        FakeDaemon(
            mapOf(
                VaultRpcHandler.INTERNXT_PASSWORD_SET to """{"ok":true}""",
                VaultRpcHandler.INTERNXT_PASSWORD_CLEAR to """{"ok":true,"removed":false}""",
            ),
        ).use {
            val set = reply(run(*setArgs, "--json", stdin = setStdin))
            assertNull(set["warnings"], "an older daemon, or a clean write: $set")
            val cleared = reply(run(*clearArgs, "--json", stdin = clearStdin))
            assertNull(cleared["warnings"], "$cleared")
            val (_, _, err) = run(*setArgs, stdin = setStdin)
            assertFalse(err.contains("Warning"), err)
        }
    }
}
