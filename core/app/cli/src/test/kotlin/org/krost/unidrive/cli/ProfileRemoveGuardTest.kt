package org.krost.unidrive.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.krost.unidrive.sync.IpcServer
import org.krost.unidrive.sync.PresenceProofs
import org.krost.unidrive.sync.ProcessLock
import org.krost.unidrive.sync.SyncConfig
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `profile remove` behind `[general] require_presence`: the proof over its own flags, and the live-mount refusal of
 * `--stop`. The helper is a seam ([PresenceFixture]); the daemon is a process lock and a listening socket in a temp folder.
 */
class ProfileRemoveGuardTest {
    private lateinit var dir: Path
    private lateinit var socketDir: Path
    private lateinit var presence: PresenceFixture
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err
    private var holder: ProcessLock? = null
    private var listener: ServerSocketChannel? = null

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("profile-remove-guard")
        socketDir = Files.createDirectories(dir.resolve("sock"))
        presence = PresenceFixture(dir)
        ProfileRemoveHooks.socketPath = { socketDir.resolve("$it.sock") }
        ProfileRemoveHooks.requestShutdown = { error("the daemon must not be asked") }
        ProfileRemoveHooks.liveMount = { false }
        ProfileRemoveHooks.stopWaitMs = 2_000
        ProfileRemoveHooks.cacheRoot = { dir.resolve("cache") }
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        writeConfig("destructive")
        presence.enroll("gone")
        Files.createDirectories(dir.resolve("roots").resolve("gone"))
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        holder?.unlock()
        listener?.close()
        presence.close()
        ProfileRemoveHooks.socketPath = { IpcServer.defaultSocketPath(it) }
        ProfileRemoveHooks.requestShutdown = { requestDaemonShutdown(it) }
        ProfileRemoveHooks.liveMount = { StaleMountDetector.hasLiveMountForSocket(it.toString()) }
        ProfileRemoveHooks.stopWaitMs = 15_000
        ProfileRemoveHooks.cacheRoot = { org.krost.unidrive.sync.SyncEngine.defaultHydrationCacheRoot() }
        dir.toFile().deleteRecursively()
    }

    private fun toml(p: Path) = p.toString().replace('\\', '/')

    private fun writeConfig(
        policy: String?,
        helper: Boolean = true,
    ) {
        Files.writeString(
            dir.resolve("config.toml"),
            presence.general(policy, helper) +
                """
                default_profile = "gone"

                [providers.gone]
                type = "localfs"
                mode = "mirror"
                sync_root = "${toml(dir.resolve("roots").resolve("gone"))}"
                root_path = "${toml(dir.resolve("remote-gone"))}"
                """.trimIndent() + "\n",
        )
    }

    private fun run(vararg args: String): Int {
        out.reset()
        err.reset()
        val code = CommandLine(Main()).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        return code
    }

    private fun reply(): JsonObject = Json.parseToJsonElement(out.toString(Charsets.UTF_8).trim()).jsonObject

    private fun errorToken(): String {
        val r = reply()
        assertFalse(r.getValue("ok").jsonPrimitive.boolean)
        return r.getValue("error").jsonPrimitive.content
    }

    private fun removed() = "gone" !in SyncConfig.parseRaw(Files.readString(dir.resolve("config.toml"))).providers.keys

    private fun flags(
        keepData: Boolean = false,
        forceMount: Boolean = false,
    ): JsonObject =
        buildJsonObject {
            put("profile", "gone")
            put("keep_data", keepData)
            put("force_pending", false)
            put("force_mount", forceMount)
        }

    private fun fakeDaemon() {
        holder = ProcessLock(dir.resolve("gone").resolve(".lock")).also { assertTrue(it.tryLock(ProcessLock.Mode.DAEMON)) }
        listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { it.bind(UnixDomainSocketAddress.of(socketDir.resolve("gone.sock"))) }
    }

    private fun daemonStopsWhenAsked() {
        ProfileRemoveHooks.requestShutdown = { endpoint ->
            holder?.unlock()
            holder = null
            listener?.close()
            Files.deleteIfExists(endpoint.socketPath)
            true
        }
    }

    @Test
    fun policy_off_keeps_every_command_as_it_was() {
        writeConfig("off", helper = false)
        presence.mustNotBeCalled()
        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), err.toString())
        assertTrue(removed())
    }

    @Test
    fun profile_remove_refuses_without_a_proof() {
        writeConfig("destructive", helper = false)
        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))
        assertEquals("presence_unavailable", errorToken())
        assertFalse(removed())
        assertTrue(Files.isDirectory(dir.resolve("roots").resolve("gone")))
    }

    @Test
    fun profile_remove_runs_with_a_proof_for_its_own_flags() {
        presence.approves()
        assertEquals(0, run("profile", "remove", "gone", "--yes", "--json"), err.toString())
        assertTrue(removed())
        val message = String(presence.messages.single())
        assertEquals(String(PresenceProofs.message("gone", "profile.remove", PresenceProofs.paramsHash(flags()), message.substringAfterLast('|'))), message)
    }

    @Test
    fun a_proof_for_other_flags_does_not_count() {
        presence.signsInstead { it.withParamsHash(flags(keepData = true)) }
        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))
        assertEquals("presence_invalid", errorToken())
        assertFalse(removed())
    }

    @Test
    fun a_declined_prompt_removes_nothing() {
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("declined") }
        assertEquals(1, run("profile", "remove", "gone", "--yes", "--json"))
        assertEquals("presence_declined", errorToken())
        assertFalse(removed())
    }

    @Test
    fun profile_remove_stop_refuses_under_a_live_mount() {
        fakeDaemon()
        ProfileRemoveHooks.liveMount = { true }
        presence.mustNotBeCalled()
        assertEquals(1, run("profile", "remove", "gone", "--yes", "--stop", "--json"))
        assertEquals("mount_live", errorToken())
        assertFalse(removed())
    }

    @Test
    fun force_mount_needs_its_own_proof() {
        fakeDaemon()
        ProfileRemoveHooks.liveMount = { true }
        presence.signsInstead { it.withParamsHash(flags(forceMount = false)) }
        assertEquals(1, run("profile", "remove", "gone", "--yes", "--stop", "--force-mount", "--json"))
        assertEquals("presence_invalid", errorToken())
        assertFalse(removed())
    }

    @Test
    fun force_mount_with_its_proof_stops_the_daemon_and_removes() {
        fakeDaemon()
        daemonStopsWhenAsked()
        ProfileRemoveHooks.liveMount = { true }
        presence.approves()
        assertEquals(0, run("profile", "remove", "gone", "--yes", "--stop", "--force-mount", "--json"), err.toString())
        assertTrue(removed())
        val message = String(presence.messages.single())
        assertTrue(message.contains(PresenceProofs.paramsHash(flags(forceMount = true))))
    }

    @Test
    fun stop_without_a_live_mount_needs_no_force_mount() {
        fakeDaemon()
        daemonStopsWhenAsked()
        presence.approves()
        assertEquals(0, run("profile", "remove", "gone", "--yes", "--stop", "--json"), err.toString())
        assertTrue(removed())
    }
}
