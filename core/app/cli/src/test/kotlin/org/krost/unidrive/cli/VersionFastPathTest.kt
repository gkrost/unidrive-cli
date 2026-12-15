package org.krost.unidrive.cli

import picocli.CommandLine
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#1392: a bare `--version` answers before logback, picocli's model, config or vault are touched. */
class VersionFastPathTest {
    private fun fast(vararg args: String): Pair<Boolean, String> {
        val buf = ByteArrayOutputStream()
        val handled = printVersionFastPath(arrayOf(*args), PrintStream(buf, true, Charsets.UTF_8))
        return handled to buf.toString(Charsets.UTF_8)
    }

    @Test
    fun a_bare_version_flag_prints_the_line_picocli_prints() {
        val picocli = ByteArrayOutputStream()
        val cmd = CommandLine(Main()).apply { out = java.io.PrintWriter(picocli, true, Charsets.UTF_8) }
        assertEquals(0, cmd.execute("--version"))
        for (flag in listOf("--version", "-V")) {
            val (handled, printed) = fast(flag)
            assertTrue(handled, "$flag is handled by the fast path")
            assertEquals(picocli.toString(Charsets.UTF_8).trim(), printed.trim(), "$flag prints the same line as picocli")
        }
    }

    @Test
    fun the_fast_path_prints_the_contract_level_as_its_third_line() {
        for (flag in listOf("--version", "-V")) {
            val lines = fast(flag).second.lines().filter { it.isNotEmpty() }
            assertEquals(3, lines.size, "$flag prints three lines: $lines")
            assertEquals(BuildInfoReport.versionLine(), lines[0])
            assertEquals("IPC contract level ${DaemonRuntime.IPC_CONTRACT_LEVEL}", lines[2])
        }
    }

    @Test
    fun any_other_argument_list_takes_the_normal_path_and_prints_nothing() {
        for (args in listOf(
            arrayOf("-c", "/tmp/x", "--version"),
            arrayOf("--version", "ls"),
            arrayOf("--help"),
            arrayOf("ls"),
            arrayOf(),
        )) {
            val (handled, printed) = fast(*args)
            assertFalse(handled, "${args.toList()} is not a bare version request")
            assertEquals("", printed)
        }
    }
}
