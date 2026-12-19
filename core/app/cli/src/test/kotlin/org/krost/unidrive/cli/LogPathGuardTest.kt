package org.krost.unidrive.cli

import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps a WARN, ERROR or INFO call from naming a path in clear: a call in a main source file whose arguments (outside
 * the words of its string literals) mention an identifier with a path-like camelCase component (`path`, `dir`, `file`,
 * `folder`, `root`, `target` or `trigger`), or the bare word `name`, must pass the path through `LogPath`, or be listed
 * in `log-path-guard-baseline.txt`. The baseline holds the sites of today and only shrinks: a listed site that was
 * converted or removed must be taken out of the list.
 */
class LogPathGuardTest {
    private val scratch = TestScratch.directory("log-path-guard")

    @Test
    fun `a new warn with a path argument fails the guard`() {
        val source =
            """
            class X {
                fun a() {
                    log.warn("x {}", path)
                    LogPath.error(log, "z {}", LogPath.hashed(remotePath), file)
                    log.error(
                        "y {}",
                        remotePath,
                    )
                    log.warn("inline ${'$'}{file.fileName} gone")
                    log.warn("short ${'$'}dir gone")
                    log.info("loaded {}", syncRoot)
                    log.info("watching {}", item.targetFolder)
                    log.warn("d {}", triggerPath)
                    log.warn("u {}", ROOT_DIR)
                    log.warn("a {}", URLPath)
                    log.warn("v {}", v2Folder)
                    log.warn("p {} {}", profile, pathless)
                }
            }
            """.trimIndent()
        val findings = scanFixture("m/src/main/kotlin/X.kt", source)
        assertEquals(
            listOf(
                "m/src/main/kotlin/X.kt|log.warn(\"x {}\", path)",
                "m/src/main/kotlin/X.kt|LogPath.error(log, \"z {}\", LogPath.hashed(remotePath), file)",
                "m/src/main/kotlin/X.kt|log.error( \"y {}\", remotePath, )",
                "m/src/main/kotlin/X.kt|log.warn(\"inline ${'$'}{file.fileName} gone\")",
                "m/src/main/kotlin/X.kt|log.warn(\"short ${'$'}dir gone\")",
                "m/src/main/kotlin/X.kt|log.info(\"loaded {}\", syncRoot)",
                "m/src/main/kotlin/X.kt|log.info(\"watching {}\", item.targetFolder)",
                "m/src/main/kotlin/X.kt|log.warn(\"d {}\", triggerPath)",
                "m/src/main/kotlin/X.kt|log.warn(\"u {}\", ROOT_DIR)",
                "m/src/main/kotlin/X.kt|log.warn(\"a {}\", URLPath)",
                "m/src/main/kotlin/X.kt|log.warn(\"v {}\", v2Folder)",
            ),
            findings,
        )
    }

    @Test
    fun `a call that converts its path or names none passes the guard`() {
        val source =
            """
            class X {
                fun a() {
                    log.warn("x {}", LogPath.of(path))
                    LogPath.warn(log, "x {} {}", LogPath.hashed(path), LogPath.atDebug(e.message))
                    LogPath.info(fileLog, "x {}", LogPath.hashed(remotePath))
                    log.warn("x {} -> {}", LogPath.of(path), LogPath.of(remotePath))
                    log.warn("folded {} in {}", LogPath.of(paths.fold("") { acc, path -> acc + path }), LogPath.of(dir))
                    log.warn("failed: {}", e.message)
                    log.warn("the path, name, file and dir words in a literal are only words")
                    // log.warn("x {}", path)
                    log.debug("x {}", path)
                    log.info("{} items under {}", count, LogPath.of(syncRoot))
                    log.info("paths, pathless and triggers are no components: {} {} {}", paths, pathless, triggers)
                    logWarn("x {}", path)
                }
            }
            """.trimIndent()
        assertEquals(emptyList(), scanFixture("m/src/main/kotlin/X.kt", source))
    }

    @Test
    fun `a call with one converted and one unconverted path argument fails the guard`() {
        val source =
            """
            class X {
                fun a() {
                    log.warn("x {} -> {}", LogPath.of(path), name)
                    log.error(
                        "y {} in {}",
                        LogPath.of(remotePath),
                        file,
                    )
                }
            }
            """.trimIndent()
        val findings = scanFixture("m/src/main/kotlin/X.kt", source)
        assertEquals(2, findings.size, findings.toString())
    }

    @Test
    fun `only main sources are scanned`() {
        val source = """log.warn("x {}", path)"""
        assertEquals(emptyList(), scanFixture("m/src/test/kotlin/XTest.kt", source))
        assertEquals(emptyList(), scanFixture("m/build/generated/src/main/kotlin/G.kt", source))
    }

    @Test
    fun `every site that names a path is listed in the baseline or converted`() {
        val unlisted = unlisted(scan(repositoryCore()), baseline())
        assertTrue(
            unlisted.isEmpty(),
            "WARN, ERROR and INFO calls that name a path in clear: pass it through LogPath.of(...) and log the clear path at DEBUG.\n" +
                unlisted.joinToString("\n"),
        )
    }

    @Test
    fun `the baseline lists no site that no longer exists`() {
        val stale = unlisted(baseline(), scan(repositoryCore()))
        assertTrue(stale.isEmpty(), "Remove from log-path-guard-baseline.txt (converted or gone):\n" + stale.joinToString("\n"))
    }

    private fun scanFixture(
        relative: String,
        source: String,
    ): List<String> {
        val root = Files.createTempDirectory(scratch, "fixture")
        val file = root.resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, source)
        return scan(root)
    }

    private fun unlisted(
        sites: List<String>,
        allowed: List<String>,
    ): List<String> {
        val remaining = allowed.groupingBy { it }.eachCount().toMutableMap()
        return sites.filter { site ->
            val left = remaining[site] ?: 0
            if (left > 0) remaining[site] = left - 1
            left == 0
        }
    }

    private fun baseline(): List<String> =
        checkNotNull(javaClass.getResourceAsStream("/log-path-guard-baseline.txt")) { "baseline missing" }
            .bufferedReader()
            .readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }

    private fun repositoryCore(): Path {
        var d: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (d != null) {
            if (Files.exists(d.resolve("settings.gradle.kts")) && Files.isDirectory(d.resolve("app"))) return d
            d = d.parent
        }
        error("core/ not found above ${System.getProperty("user.dir")}")
    }

    private fun scan(root: Path): List<String> =
        Files.walk(root).use { files ->
            files
                .filter { it.toString().endsWith(".kt") }
                .map { root.relativize(it).toString().replace('\\', '/') }
                .filter { "/src/main/" in "/$it" && "/build/" !in "/$it" }
                .toList()
        }.sorted().flatMap { relative ->
            findings(relative, Files.readString(root.resolve(relative)))
        }

    // `LogPath.warn(log, format, ...)` (and error, info) is a call too: its arguments are checked like those of `log.warn`.
    private val callStart = Regex("""(?:\b\w*(?:[Ll]og|[Ll]ogger|LOG)|getLogger\([^)]*\)|\bLogPath)\.(warn|error|info)\(""")
    private val identifier = Regex("""\b[A-Za-z_][A-Za-z0-9_]*\b""")
    private val camelBoundary = Regex("""_|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])""")
    private val pathComponents = setOf("path", "dir", "file", "folder", "root", "target", "trigger")

    // An identifier names a path when one of its camelCase components is path-like (`remotePath`, `syncRoot`,
    // `fileName`, `ROOT_DIR`), or it is the bare word `name`.
    private fun namesPath(argument: String): Boolean =
        identifier.findAll(argument).any { m ->
            m.value == "name" || m.value.split(camelBoundary).any { it.lowercase() in pathComponents }
        }

    // Entries are "<file>|<call with its white space collapsed>"; a call is one when an argument names a path that
    // the argument itself does not pass through LogPath, even if another argument is converted.
    private fun findings(
        relative: String,
        text: String,
    ): List<String> =
        callStart.findAll(text).mapNotNull { m ->
            val lineStart = text.lastIndexOf('\n', m.range.first) + 1
            if (text.substring(lineStart, m.range.first).trimStart().let { it.startsWith("*") || it.startsWith("//") }) return@mapNotNull null
            val (end, code) = callBody(text, m.range.last + 1)
            val helper = text.startsWith("LogPath.", m.range.first)
            if (!arguments(code).drop(if (helper) 1 else 0).any { argument -> namesPath(argument) && "LogPath." !in argument }) return@mapNotNull null
            "$relative|" + text.substring(m.range.first, end).replace(Regex("""\s+"""), " ")
        }.toList()

    // The arguments of a call: its code split at the commas outside every nested call and lambda.
    private fun arguments(code: String): List<String> {
        val arguments = mutableListOf<String>()
        var start = 0
        var parens = 0
        var braces = 0
        code.forEachIndexed { index, c ->
            when (c) {
                '(' -> parens++
                ')' -> parens--
                '{' -> braces++
                '}' -> braces--
                ',' ->
                    if (parens == 0 && braces == 0) {
                        arguments += code.substring(start, index)
                        start = index + 1
                    }
            }
        }
        arguments += code.substring(start)
        return arguments
    }

    // The code of a call from just after its "(" to its matching ")": string text is left out, string templates are kept.
    private fun callBody(
        text: String,
        from: Int,
    ): Pair<Int, String> = CodeScan(text, from).run()

    private class CodeScan(
        private val text: String,
        private var i: Int,
    ) {
        private val code = StringBuilder()
        private val stack = ArrayDeque<Char>()
        private var depth = 1

        fun run(): Pair<Int, String> {
            while (i < text.length) {
                val c = text[i]
                val inLiteral = stack.lastOrNull().let { it == 'S' || it == 'R' }
                if (inLiteral) literal(c) else if (code(c)) return (i + 1) to code.toString()
                i++
            }
            return text.length to code.toString()
        }

        private fun literal(c: Char) {
            val raw = stack.last() == 'R'
            when {
                !raw && c == '\\' -> i++
                !raw && c == '"' -> stack.removeLast()
                raw && text.startsWith("\"\"\"", i) -> {
                    stack.removeLast()
                    i += 2
                }
                c == '$' && text.startsWith("{", i + 1) -> {
                    stack.addLast('{')
                    code.append(' ')
                    i++
                }
                c == '$' && i + 1 < text.length && text[i + 1].isLetter() -> {
                    var j = i + 1
                    while (j < text.length && (text[j].isLetterOrDigit() || text[j] == '_')) j++
                    code.append(' ').append(text, i + 1, j).append(' ')
                    i = j - 1
                }
            }
        }

        // True when the call's closing parenthesis is at the current position.
        private fun code(c: Char): Boolean {
            when (c) {
                '"' -> openString()
                '\'' -> skipCharLiteral()
                '{' -> {
                    stack.addLast('{')
                    code.append(c)
                }
                '}' -> {
                    if (stack.isNotEmpty()) stack.removeLast()
                    code.append('}')
                }
                else -> {
                    if (c == '(') depth++
                    if (c == ')') depth--
                    if (depth == 0 && stack.isEmpty()) return true
                    code.append(c)
                }
            }
            return false
        }

        private fun openString() {
            if (text.startsWith("\"\"\"", i)) {
                stack.addLast('R')
                i += 2
            } else {
                stack.addLast('S')
            }
        }

        private fun skipCharLiteral() {
            val close = text.indexOf('\'', if (text.startsWith("\\", i + 1)) i + 3 else i + 2)
            if (close >= 0) i = close
        }
    }
}
