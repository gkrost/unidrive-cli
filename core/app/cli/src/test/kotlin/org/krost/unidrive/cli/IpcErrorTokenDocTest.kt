package org.krost.unidrive.cli

import org.krost.unidrive.ipc.IpcErrorTokens
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The docs side of the error-token registry (gkrost/unidrive-cli#266 slice I7). `docs/dev/specs/ipc-error-tokens.md` is
 * generated from [IpcErrorTokens]; a new token without a regenerated file fails here (regenerate with
 * `UPDATE_IPC_TOKEN_DOC=1 ./gradlew :app:cli:test --tests '*IpcErrorTokenDocTest*'`). The hand-written meaning table of
 * ipc-write-protocol.md section 7 is checked against the registry: a token it names that the registry does not have fails.
 */
class IpcErrorTokenDocTest {
    private val specs = File("../../../docs/dev/specs").canonicalFile

    private fun generated(): String =
        buildString {
            appendLine("# IPC error tokens")
            appendLine()
            appendLine("Generated from `IpcErrorTokens` (`:app:ipc-model`) by `IpcErrorTokenDocTest`; do not edit by hand.")
            appendLine("The meaning of each token and the verbs that raise it are in [ipc-write-protocol.md](ipc-write-protocol.md)")
            appendLine("section 7, [ipc-authentication.md](ipc-authentication.md) section 6 and [cli-auth-check.md](cli-auth-check.md).")
            appendLine("A client matches the text before the first `: `; a bare token never gains a suffix.")
            appendLine()
            appendLine("| Token | Wire form |")
            appendLine("|---|---|")
            IpcErrorTokens.entries.forEach {
                appendLine("| `${it.token}` | " + (if (it.parameterised) "`${it.token}: <payload>` (parameterised)" else "bare") + " |")
            }
        }

    @Test
    fun the_generated_token_table_matches_the_registry() {
        val file = File(specs, "ipc-error-tokens.md")
        val expected = generated().lines().joinToString("\n") { it.trimEnd() }
        if (System.getenv("UPDATE_IPC_TOKEN_DOC") == "1") file.writeText(expected)
        assertTrue(file.isFile, "${file.path} exists (regenerate with UPDATE_IPC_TOKEN_DOC=1)")
        assertEquals(expected, file.readText(), "ipc-error-tokens.md is the registry's table (regenerate with UPDATE_IPC_TOKEN_DOC=1)")
    }

    @Test
    fun every_token_of_the_section_7_table_is_in_the_registry() {
        val text = File(specs, "ipc-write-protocol.md").readText()
        val section = text.substringAfter("## 7. Error tokens").substringBefore("## 8.")
        val named =
            section.lines()
                .filter { it.startsWith("| `") }
                .flatMap { Regex("`([^`]+)`").findAll(it.split("|")[1]).map { m -> m.groupValues[1] }.toList() }
                .map { Regex("^[a-z0-9_]+").find(it)?.value ?: it }
        assertTrue(named.size > 60, "the table was read (${named.size} tokens)")
        assertEquals(emptyList(), named.filter { IpcErrorTokens.of(it) == null }, "section 7 names only registry tokens")
    }
}
