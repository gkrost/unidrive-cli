package org.krost.unidrive.cli

import org.krost.unidrive.testing.TestScratch
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Keeps a WARN or ERROR call from naming a path in clear: a call in a main source file whose arguments (outside the
 * words of its string literals) mention a path word must pass the path through `LogPath`, or be listed in
 * `log-path-guard-baseline.txt`. A path word is one of `path`, `dir`, `file`, `folder`, `root`, `target`, `trigger`,
 * spelled as a whole word (lowercase, capitalized or upper snake) or as a component of a camelCase or snake_case
 * identifier (`remotePath`, `profileDir`, `syncRoot`, `scopeRoots`), plural allowed; plus the bare word `name`. A name
 * that does not say path (`profileName`, `key`, `from`, `to`, `parked`) stays outside — converting those sites is the
 * discipline of the groups, not something this guard can see. The baseline holds the sites of today and only shrinks:
 * a listed site that was converted or removed must be taken out of the list.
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
                    log.error(
                        "y {}",
                        remotePath,
                    )
                    log.warn("inline ${'$'}{file.fileName} gone")
                    log.warn("short ${'$'}dir gone")
                    log.warn("renamed {}", target)
                    log.warn("gone {}", profileDir)
                    log.warn("outside {}", syncRoot)
                    log.warn("started {}", uploadTrigger)
                    log.warn("walking {}", scopeRoots)
                    log.warn("stuck {}", LOCAL_STATE_DIR)
                }
            }
            """.trimIndent()
        val findings = scanFixture("m/src/main/kotlin/X.kt", source)
        assertEquals(10, findings.size, findings.toString())
    }

    @Test
    fun `a call that converts its path or names none passes the guard`() {
        val source =
            """
            class X {
                fun a() {
                    log.warn("x {}", LogPath.of(path))
                    log.warn("x {} -> {}", LogPath.of(path), LogPath.of(remotePath))
                    log.warn("folded {} in {}", LogPath.of(paths.fold("") { acc, path -> acc + path }), LogPath.of(dir))
                    log.warn("failed: {}", e.message)
                    log.warn("the path, name, file and dir words in a literal are only words")
                    log.warn("a name that does not say path stays outside: {}", profileName)
                    log.warn("an s3 key is the owning group's discipline: {}", key)
                    // log.warn("x {}", path)
                    log.debug("x {}", path)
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
            "WARN/ERROR calls that name a path in clear: pass it through LogPath.of(...) and log the clear path at DEBUG.\n" +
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

    private val callStart = Regex("""(?:\b\w*(?:[Ll]og|[Ll]ogger|LOG)|getLogger\([^)]*\))\.(warn|error)\(""")

    // A path word: whole word (lowercase, capitalized, upper snake) or camelCase/snake_case component, optional
    // plural s; plus the bare word `name`. Deliberately no `name` as a component (profileName) and no `key` — see
    // the class KDoc.
    private val pathWord = Regex(
        """(?<![A-Za-z0-9])(?:path|dir|file|folder|root|target|trigger)s?(?![a-z0-9])|""" +
            """(?<![A-Za-z0-9])(?:Path|Dir|File|Folder|Root|Target|Trigger)s?(?![a-z0-9])|""" +
            """(?<![A-Za-z0-9])(?:PATH|DIR|FILE|FOLDER|ROOT|TARGET|TRIGGER)(?![A-Za-z0-9])|""" +
            """(?<=[a-z0-9])(?:Path|Dir|File|Folder|Root|Target|Trigger)s?(?![a-z0-9])|""" +
            """(?<![A-Za-z0-9_])name(?![A-Za-z0-9_])""",
    )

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
            if (!arguments(code).any { argument -> pathWord.containsMatchIn(argument) && "LogPath." !in argument }) return@mapNotNull null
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
