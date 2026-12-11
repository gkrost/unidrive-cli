package org.krost.unidrive.cli

import org.krost.unidrive.testing.TestScratch
import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * gkrost/unidrive-cli#1456: a config key with the wrong TOML type ends a command with exit 1, like the invalid escape,
 * and one `Error:` line in the house wording, not ktoml's developer text.
 */
class ConfigWrongTypeExitTest {
    @Test
    fun `a wrong-typed key ends the command with exit 1 and one Error line naming file line key and type`() {
        val dir = TestScratch.directory("config-wrong-type")
        try {
            val root = Files.createDirectories(dir.resolve("local")).toString().replace('\\', '/')
            val file = dir.resolve("config.toml")
            Files.writeString(file, "[providers.test]\ntype = \"localfs\"\nsync_root = \"$root\"\nwebhook = \"yes\"\n")
            val err = ByteArrayOutputStream()
            val originalErr = System.err
            val exit =
                try {
                    System.setErr(PrintStream(err, true, Charsets.UTF_8))
                    val cmd = CommandLine(Main())
                    cmd.executionExceptionHandler = cliExecutionExceptionHandler
                    cmd.execute("-c", dir.toString(), "-p", "test", "trash", "list")
                } finally {
                    System.setErr(originalErr)
                }
            val lines = err.toString(Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() }
            assertEquals(1, exit, lines.joinToString("\n"))
            assertEquals(
                listOf(
                    "Error: $file line 4: the key 'webhook' must be true or false (e.g. webhook = true); " +
                        "the file gives 'yes', which does not fit. " +
                        "docs/config-schema/config.schema.json lists every key with the type it takes.",
                ),
                lines,
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
