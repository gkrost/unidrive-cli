package org.krost.unidrive.cli

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.krost.unidrive.io.XTRA_PASSPHRASE_ENV
import org.krost.unidrive.sync.PresenceProofs
import org.krost.unidrive.testing.TestScratch
import org.krost.unidrive.xtra.XtraAgeKeyStore
import org.krost.unidrive.xtra.XtraSymmetricKeyStore
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `xtra export-key` and `xtra export-age` behind `[general] require_presence`, and their refusal of a directory inside a sync root. */
class XtraExportGuardTest {
    private val pass = "export-guard-pass-1234"
    private lateinit var dir: Path
    private lateinit var syncRoot: Path
    private lateinit var backup: Path
    private lateinit var presence: PresenceFixture
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("xtra-export-guard")
        syncRoot = Files.createDirectories(dir.resolve("roots").resolve("work"))
        backup = Files.createDirectories(dir.resolve("backup"))
        presence = PresenceFixture(dir)
        writeConfig("destructive")
        presence.enroll("work")
        XtraSymmetricKeyStore(dir.resolve("xtra-sym.key")).generate(pass.toCharArray())
        XtraAgeKeyStore(dir.resolve("xtra-age.key")).generate(pass.toCharArray())
    }

    @AfterTest
    fun tearDown() {
        XtraExportHooks.liveMounts = { StaleMountDetector.unidriveFuseMountpoints().map(Path::of) }
        System.setOut(originalOut)
        System.setErr(originalErr)
        presence.close()
        dir.toFile().deleteRecursively()
    }

    private fun writeConfig(
        policy: String?,
        helper: Boolean = true,
        root: Path = syncRoot,
        mode: String = "mirror",
    ) {
        Files.writeString(
            dir.resolve("config.toml"),
            presence.general(policy, helper) +
                """
                default_profile = "work"

                [providers.work]
                type = "localfs"
                mode = "$mode"
                sync_root = "${root.toString().replace('\\', '/')}"
                root_path = "${dir.resolve("remote").toString().replace('\\', '/')}"
                """.trimIndent() + "\n",
        )
    }

    private fun run(vararg args: String): Int {
        out.reset()
        err.reset()
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        val main =
            Main().also {
                it.passphraseSourcesFactory = {
                    PassphraseSources(env = { name -> if (name == XTRA_PASSPHRASE_ENV) pass else null }, consolePresent = { false })
                }
            }
        val code = CommandLine(main).execute("-c", dir.toString(), *args)
        System.out.flush()
        System.err.flush()
        return code
    }

    private fun errText() = err.toString(Charsets.UTF_8)

    private fun keyParams(directory: Path) =
        buildJsonObject {
            put("directory", directory.toAbsolutePath().normalize().toString())
            put("algorithm", "aes-gcm-sym")
        }

    @Test
    fun policy_off_keeps_every_command_as_it_was() {
        writeConfig("off", helper = false)
        presence.mustNotBeCalled()
        assertEquals(0, run("xtra", "export-key", "--output", backup.toString()), errText())
        assertTrue(Files.exists(backup.resolve("xtra-sym.key")))
        assertEquals(0, run("xtra", "export-age", "--output", backup.toString()), errText())
        assertTrue(Files.exists(backup.resolve("xtra-age-identity.txt")))
    }

    @Test
    fun export_refuses_without_a_proof() {
        writeConfig("destructive", helper = false)
        assertEquals(1, run("xtra", "export-key", "--output", backup.toString()))
        assertTrue("presence_unavailable" in errText(), errText())
        assertEquals(1, run("xtra", "export-age", "--output", backup.toString()))
        assertTrue("presence_unavailable" in errText(), errText())
        assertFalse(Files.exists(backup.resolve("xtra-sym.key")))
        assertFalse(Files.exists(backup.resolve("xtra-age-identity.txt")))
    }

    @Test
    fun export_runs_with_a_proof_for_its_directory_and_algorithm() {
        presence.approves()
        assertEquals(0, run("xtra", "export-key", "--output", backup.toString()), errText())
        assertTrue(Files.exists(backup.resolve("xtra-sym.key")))
        val message = String(presence.messages.single())
        assertEquals(
            String(PresenceProofs.message("work", "xtra.export_key", PresenceProofs.paramsHash(keyParams(backup)), message.substringAfterLast('|'))),
            message,
        )
        assertEquals(0, run("xtra", "export-age", "--output", backup.toString()), errText())
        assertTrue(String(presence.messages.last()).startsWith("unidrive-presence-v1|4:work|xtra.export_age|"))
    }

    @Test
    fun a_proof_for_other_flags_does_not_count() {
        presence.signsInstead { it.withParamsHash(keyParams(dir.resolve("elsewhere"))) }
        assertEquals(1, run("xtra", "export-key", "--output", backup.toString()))
        assertTrue("presence_invalid" in errText(), errText())
        assertFalse(Files.exists(backup.resolve("xtra-sym.key")))
        assertEquals(1, run("xtra", "export-age", "--output", backup.toString()))
        assertTrue("presence_invalid" in errText(), errText())
        assertFalse(Files.exists(backup.resolve("xtra-age-identity.txt")))
    }

    @Test
    fun export_refuses_a_directory_inside_a_sync_root() {
        presence.mustNotBeCalled()
        for (verb in listOf("export-key", "export-age")) {
            assertEquals(1, run("xtra", verb, "--output", syncRoot.toString()), verb)
            assertTrue("inside_sync_root" in errText(), errText())
        }
        assertTrue(Files.list(syncRoot).use { it.count() } == 0L, "nothing was written into the sync root")
    }

    @Test
    fun export_refuses_a_directory_inside_a_sync_root_also_under_policy_off() {
        writeConfig("off", helper = false)
        presence.mustNotBeCalled()
        val nested = Files.createDirectories(syncRoot.resolve("nested"))
        assertEquals(1, run("xtra", "export-key", "--output", nested.toString()))
        assertTrue("inside_sync_root" in errText(), errText())
    }

    @Test
    fun export_refuses_a_symlinked_directory_inside_a_sync_root() {
        val link = backup.resolve("looks-harmless")
        assumeTrue("symbolic links are not available here", runCatching { Files.createSymbolicLink(link, syncRoot) }.isSuccess)
        presence.mustNotBeCalled()
        for (verb in listOf("export-key", "export-age")) {
            assertEquals(1, run("xtra", verb, "--output", link.toString()), verb)
            assertTrue("inside_sync_root" in errText(), errText())
        }
        assertTrue(Files.list(syncRoot).use { it.count() } == 0L, "nothing was written through the link")
    }

    @Test
    fun export_refuses_a_new_directory_under_a_symlink_into_a_sync_root() {
        val link = backup.resolve("looks-harmless")
        assumeTrue("symbolic links are not available here", runCatching { Files.createSymbolicLink(link, syncRoot) }.isSuccess)
        presence.mustNotBeCalled()
        for (verb in listOf("export-key", "export-age")) {
            assertEquals(1, run("xtra", verb, "--output", link.resolve("new").resolve("deeper").toString()), verb)
            assertTrue("inside_sync_root" in errText(), errText())
        }
        assertTrue(Files.list(syncRoot).use { it.count() } == 0L, "nothing was created through the link")
    }

    @Test
    fun export_refuses_a_directory_inside_a_not_yet_existing_sync_root_under_a_symlink() {
        val real = Files.createDirectories(dir.resolve("real"))
        val link = dir.resolve("via-link")
        assumeTrue("symbolic links are not available here", runCatching { Files.createSymbolicLink(link, real) }.isSuccess)
        writeConfig("destructive", root = link.resolve("later"))
        presence.mustNotBeCalled()
        assertEquals(1, run("xtra", "export-key", "--output", real.resolve("later").resolve("keys").toString()))
        assertTrue("inside_sync_root" in errText(), errText())
        assertFalse(Files.exists(real.resolve("later")))
    }

    @Test
    fun export_refuses_a_directory_inside_a_mount_profile_s_mount_root() {
        writeConfig("destructive", mode = "mount")
        presence.mustNotBeCalled()
        assertEquals(1, run("xtra", "export-key", "--output", syncRoot.resolve("keys").toString()))
        assertTrue("inside_sync_root" in errText(), errText())
        assertFalse(Files.exists(syncRoot.resolve("keys")))
    }

    @Test
    fun export_refuses_a_directory_inside_a_live_unidrive_mount() {
        val mountpoint = Files.createDirectories(dir.resolve("mnt"))
        XtraExportHooks.liveMounts = { listOf(mountpoint.toRealPath()) }
        presence.mustNotBeCalled()
        for (verb in listOf("export-key", "export-age")) {
            assertEquals(1, run("xtra", verb, "--output", mountpoint.resolve("keys").toString()), verb)
            assertTrue("inside_sync_root" in errText(), errText())
        }
        assertFalse(Files.exists(mountpoint.resolve("keys")))
    }
}
