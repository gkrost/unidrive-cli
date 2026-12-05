package org.krost.unidrive.cli

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.CloudProvider
import org.krost.unidrive.TrashItem
import org.krost.unidrive.sync.PresenceProofs
import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `trash purge --remote --all` behind `[general] require_presence`: the proof binds the count the command listed. */
class TrashPurgeGuardTest {
    private lateinit var dir: Path
    private lateinit var presence: PresenceFixture
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err
    private val items = List(3) { TrashItem(id = "id-$it", isFolder = false, name = "f$it", sizeBytes = 1, deletedAtMs = null) }

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("trash-purge-guard")
        presence = PresenceFixture(dir)
        writeConfig("destructive")
        presence.enroll("work")
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        presence.close()
        dir.toFile().deleteRecursively()
    }

    private fun writeConfig(
        policy: String?,
        helper: Boolean = true,
    ) {
        Files.writeString(
            dir.resolve("config.toml"),
            presence.general(policy, helper) +
                """
                [providers.work]
                type = "localfs"
                mode = "mount"
                sync_root = "${dir.resolve("local").toString().replace('\\', '/')}"
                root_path = "${dir.resolve("remote").toString().replace('\\', '/')}"
                """.trimIndent() + "\n",
        )
    }

    private fun run(
        provider: CloudProvider,
        vararg args: String,
    ): Int {
        out.reset()
        err.reset()
        val main =
            object : Main() {
                override fun createProvider(): CloudProvider = provider
            }
        return CommandLine(main)
            .also { it.executionExceptionHandler = cliExecutionExceptionHandler }
            .execute("-c", dir.toString(), "-p", "work", "trash", "purge", "--remote", "--all", "--yes", "--json", *args)
    }

    @Test
    fun policy_off_keeps_every_command_as_it_was() {
        writeConfig("off", helper = false)
        presence.mustNotBeCalled()
        val provider = TrashRemoteJsonTest.TrashProvider(items)
        assertEquals(0, run(provider), err.toString())
        assertEquals(1, provider.emptied)
    }

    @Test
    fun trash_purge_refuses_without_a_proof() {
        writeConfig("destructive", helper = false)
        val provider = TrashRemoteJsonTest.TrashProvider(items)
        assertEquals(1, run(provider))
        assertTrue("presence_unavailable" in out.toString(Charsets.UTF_8), out.toString())
        assertEquals(0, provider.emptied, "nothing was emptied")
    }

    @Test
    fun trash_purge_sends_the_count_it_showed() {
        presence.approves()
        val provider = TrashRemoteJsonTest.TrashProvider(items)
        assertEquals(0, run(provider), err.toString())
        assertEquals(1, provider.emptied)
        val message = String(presence.messages.single())
        assertEquals(
            String(
                PresenceProofs.message("work", "trash.empty", PresenceProofs.paramsHash(buildJsonObject { put("expected_count", 3) }), message.substringAfterLast('|')),
            ),
            message,
        )
    }

    @Test
    fun a_proof_for_another_count_does_not_count() {
        presence.signsInstead { it.withParamsHash(buildJsonObject { put("expected_count", 2) }) }
        val provider = TrashRemoteJsonTest.TrashProvider(items)
        assertEquals(1, run(provider))
        assertTrue("presence_invalid" in out.toString(Charsets.UTF_8), out.toString())
        assertEquals(0, provider.emptied)
    }
}
