package org.krost.unidrive.hydration

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * #1161 (S7, `hydration` group, the slice's `the_clear_path_is_still_logged_at_debug` invariant over the whole
 * module): every WARN or ERROR call of `core/app/hydration/src/main` that passes a path through `LogPath.of` has a
 * DEBUG call beside it — the next log call after it — naming the same identifier in clear (an argument the
 * `LogPath.of` wrap does not cover). Per site, mechanically; [DeleteSweepAuthorizations]' helper logs both lines
 * from one body, so it satisfies the scan too.
 */
class HydrationLogPathDebugTwinTest {
    @Test
    fun `a_converted_warn_or_error_names_the_clear_path_on_a_debug_line_beside_it`() {
        val findings =
            Files.walk(hydrationMain()).use { files ->
                files
                    .filter { it.toString().endsWith(".kt") }
                    .sorted()
                    .toList()
            }.flatMap { file ->
                scan(Files.readString(file)).map { finding -> "${file.fileName}: $finding" }
            }

        assertTrue(findings.isEmpty(), "converted sites without a DEBUG twin beside them:\n${findings.joinToString("\n")}")
    }

    private fun hydrationMain(): Path {
        var d: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (d != null) {
            val candidate = d.resolve("app/hydration/src/main/kotlin")
            if (Files.isDirectory(candidate)) return candidate
            d = d.parent
        }
        error("app/hydration/src/main not found above ${System.getProperty("user.dir")}")
    }

    private val callStart = Regex("""\.(warn|error)\(""")

    /** `LogPath.of(<lowercase identifier chain>)` arguments: the identifiers the clear line must name. */
    private fun rawIdentifiers(call: String): List<String> =
        Regex("""LogPath\.of\(([a-z_][A-Za-z0-9_.]*)\)""").findAll(call).map { it.groupValues[1] }.toList()

    /** The argument text of the call whose `(` sits at [open], strings skipped while parens are counted; null when the file ends inside the call. */
    private fun argumentText(
        text: String,
        open: Int,
    ): String? {
        var depth = 0
        var i = open
        var inString = false
        while (i < text.length) {
            val c = text[i]
            when {
                inString && c == '\\' -> i++
                inString && c == '"' -> inString = false
                !inString && c == '"' -> inString = true
                !inString && c == '(' -> depth++
                !inString && c == ')' -> {
                    depth--
                    if (depth == 0) return text.substring(open + 1, i)
                }
            }
            i++
        }
        return null
    }

    /** The findings of [text]: converted WARN/ERROR calls whose clear DEBUG twin is missing. */
    private fun scan(text: String): List<String> {
        val findings = mutableListOf<String>()
        callStart.findAll(text).forEach { m ->
            val call = argumentText(text, text.indexOf('(', m.range.last)) ?: return@forEach
            val raws = rawIdentifiers(call)
            if (raws.isEmpty()) return@forEach
            val after = m.range.last + call.length
            val nextDebug = text.indexOf(".debug(", after)
            val nextWarn = callStart.find(text, after)?.range?.first ?: text.length
            val twin =
                if (nextDebug in 0 until nextWarn) {
                    val debugArgs = argumentText(text, text.indexOf('(', nextDebug)) ?: ""
                    val wrapped = rawIdentifiers(debugArgs).toSet()
                    raws.any { it in debugArgs && it !in wrapped }
                } else {
                    false
                }
            if (!twin) findings.add("`log${text.substring(m.range.first, m.range.last + 1).take(40)}…` names ${raws.joinToString()} only hashed")
        }
        return findings
    }
}
