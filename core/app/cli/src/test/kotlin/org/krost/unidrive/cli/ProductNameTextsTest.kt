package org.krost.unidrive.cli

import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * gkrost/unidrive-cli#1481: the CLI names the product Universal Drive in its description and its version output, while
 * the command stays `unidrive` and the first line of `--version` keeps the `unidrive <version>` that readers match.
 */
class ProductNameTextsTest {
    @Test
    fun the_version_output_names_Universal_Drive_after_the_unchanged_version_line() {
        val printed = ByteArrayOutputStream()
        val cmd = CommandLine(Main()).apply { out = PrintWriter(printed, true, Charsets.UTF_8) }
        assertEquals(0, cmd.execute("--version"))
        val lines = printed.toString(Charsets.UTF_8).lines().filter { it.isNotBlank() }
        assertEquals(BuildInfoReport.versionLine(), lines.first(), "the version line comes first, unchanged")
        assertTrue(Regex("""^unidrive [^ ]+ [(]""").containsMatchIn(lines.first()), lines.first())
        assertEquals(listOf("Universal Drive engine", BuildInfoReport.CONTRACT_LEVEL_LINE), lines.drop(1))
    }

    @Test
    fun the_CLI_description_names_Universal_Drive_and_the_command_stays_unidrive() {
        val spec = CommandLine(Main()).commandSpec
        assertEquals("unidrive", spec.name())
        val description = spec.usageMessage().description().joinToString(" ")
        assertTrue(description.startsWith("Universal Drive"), description)
        val help = CommandLine(Main()).usageMessage
        assertTrue("Universal Drive" in help, help)
        assertFalse("UniDrive" in help, help)
    }
}
