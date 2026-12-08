package org.krost.unidrive.cli

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.krost.unidrive.io.setPosixPermissionsIfSupported
import org.krost.unidrive.sync.PresenceProofs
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
import kotlin.test.assertTrue

/**
 * `relocate --delete-source` behind `[general] require_presence` (gkrost/unidrive-cli#1325): the delete pass is the
 * destructive step and asks for a presence proof through the unlock helper's `sign` op; the migration itself is not
 * guarded. The proof's target is `relocate.delete_source` and its params hash binds the migration whose source is
 * deleted: from, to, source path, target path.
 */
class RelocateDeleteSourceGuardTest {
    private lateinit var dir: Path
    private lateinit var presence: PresenceFixture
    private val out = ByteArrayOutputStream()
    private val err = ByteArrayOutputStream()
    private val originalOut = System.out
    private val originalErr = System.err
    private val originalIn = System.`in`

    /** The config dir, kept apart from the provider roots so a profile folder never holds a migrated file. */
    private val cfg get() = dir.resolve("config")

    @BeforeTest
    fun setUp() {
        dir = TestScratch.directory("relocate-delete-guard")
        Files.createDirectories(cfg)
        // The unlock helper's trust check judges the folder that holds it: owner-only, as the scratch itself is.
        setPosixPermissionsIfSupported(cfg, ownerRwx = true)
        presence = PresenceFixture(cfg)
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
    }

    @AfterTest
    fun tearDown() {
        System.setOut(originalOut)
        System.setErr(originalErr)
        System.setIn(originalIn)
        presence.close()
        dir.toFile().deleteRecursively()
    }

    private fun toml(p: Path) = p.toString().replace('\\', '/')

    private fun writeConfig(policy: String?) {
        Files.createDirectories(dir.resolve("src"))
        Files.createDirectories(dir.resolve("dst"))
        Files.writeString(
            cfg.resolve("config.toml"),
            presence.general(policy) +
                """
                [providers.src]
                type = "localfs"
                root_path = "${toml(dir.resolve("src"))}"

                [providers.dst]
                type = "localfs"
                root_path = "${toml(dir.resolve("dst"))}"
                """.trimIndent() + "\n",
        )
    }

    private fun write(root: Path, rel: String, content: String) {
        val f = root.resolve(rel)
        Files.createDirectories(f.parent)
        Files.writeString(f, content)
    }

    private fun run(
        stdin: String,
        vararg args: String,
    ): Int {
        out.reset()
        err.reset()
        System.setIn(ByteArrayInputStream(stdin.toByteArray(Charsets.UTF_8)))
        try {
            val c = CommandLine(Main())
            c.executionExceptionHandler = cliExecutionExceptionHandler
            return c.execute("-c", cfg.toString(), *args)
        } finally {
            System.setIn(originalIn)
        }
    }

    /** The params the delete pass of the default run binds. */
    private val params
        get() = buildJsonObject {
            put("from", "src")
            put("to", "dst")
            put("source_path", "/")
            put("target_path", "/")
        }

    @Test
    fun a_delete_source_pass_refuses_without_a_proof() {
        writeConfig("destructive")
        write(dir.resolve("src"), "a.txt", "a")
        assertTrue(run("yes\n", "relocate", "--from", "src", "--to", "dst", "--delete-source") != 0, err.toString())
        assertTrue("presence proof" in err.toString(Charsets.UTF_8), err.toString())
        assertEquals("a", Files.readString(dir.resolve("src").resolve("a.txt")), "nothing was deleted from the source")
        assertEquals("a", Files.readString(dir.resolve("dst").resolve("a.txt")), "the migration itself is not guarded and did run")
    }

    @Test
    fun a_delete_source_pass_runs_with_a_proof_bound_to_the_migration() {
        writeConfig("destructive")
        presence.enroll("src")
        presence.approves()
        write(dir.resolve("src"), "a.txt", "a")
        assertEquals(0, run("yes\n", "relocate", "--from", "src", "--to", "dst", "--delete-source"), err.toString())
        assertTrue(!Files.exists(dir.resolve("src").resolve("a.txt")), "the source file was deleted")
        assertEquals("a", Files.readString(dir.resolve("dst").resolve("a.txt")))
        val message = String(presence.messages.single())
        assertEquals(
            String(PresenceProofs.message("src", "relocate.delete_source", PresenceProofs.paramsHash(params), message.substringAfterLast('|'))),
            message,
        )
    }

    @Test
    fun a_proof_for_another_migration_does_not_delete_the_source() {
        writeConfig("destructive")
        presence.enroll("src")
        presence.signsInstead {
            it.withParamsHash(
                buildJsonObject {
                    put("from", "src")
                    put("to", "dst")
                    put("source_path", "/elsewhere")
                    put("target_path", "/")
                },
            )
        }
        write(dir.resolve("src"), "a.txt", "a")
        assertTrue(run("yes\n", "relocate", "--from", "src", "--to", "dst", "--delete-source") != 0)
        assertTrue("does not verify" in err.toString(Charsets.UTF_8), err.toString())
        assertEquals("a", Files.readString(dir.resolve("src").resolve("a.txt")), "nothing was deleted from the source")
    }

    @Test
    fun a_declined_prompt_deletes_nothing_and_asks_no_confirmation() {
        writeConfig("destructive")
        presence.enroll("src")
        CliPresenceHooks.sign = { _, _, _ -> UnlockHelper.SignResult.Refused("declined") }
        write(dir.resolve("src"), "a.txt", "a")
        assertTrue(run("yes\n", "relocate", "--from", "src", "--to", "dst", "--delete-source") != 0)
        assertTrue("declined" in err.toString(Charsets.UTF_8), err.toString())
        assertTrue(!out.toString(Charsets.UTF_8).contains("Type 'yes'"), "the user is never asked to confirm a deletion that will not run")
        assertEquals("a", Files.readString(dir.resolve("src").resolve("a.txt")), "nothing was deleted from the source")
    }

    @Test
    fun a_relocate_without_delete_source_asks_no_proof() {
        writeConfig("destructive")
        presence.mustNotBeCalled()
        write(dir.resolve("src"), "x/one.txt", "1")
        assertEquals(0, run("", "relocate", "--from", "src", "--to", "dst"), err.toString())
        assertEquals("1", Files.readString(dir.resolve("dst").resolve("x/one.txt")))
        assertEquals("1", Files.readString(dir.resolve("src").resolve("x/one.txt")), "the copy leaves the source untouched")
    }

    @Test
    fun policy_off_keeps_relocate_as_it_was() {
        writeConfig("off")
        presence.mustNotBeCalled()
        write(dir.resolve("src"), "a.txt", "a")
        assertEquals(0, run("yes\n", "relocate", "--from", "src", "--to", "dst", "--delete-source"), err.toString())
        assertTrue(!Files.exists(dir.resolve("src").resolve("a.txt")), "the delete pass ran as without the guard")
    }
}
