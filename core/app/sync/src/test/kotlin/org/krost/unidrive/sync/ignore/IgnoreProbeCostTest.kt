package org.krost.unidrive.sync.ignore

import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import org.krost.unidrive.testing.TestScratch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** gkrost/unidrive-cli#1080: the cost of asking the rule files, as the status poll pays it. */
class IgnoreProbeCostTest {
    @Test
    fun `an absent rule file is probed without an exception`() {
        val root = TestScratch.directory("ignore-probe-cost")
        try {
            val source = FileSystemIgnoreSource(root)
            val dump = root.resolve("probe.jfr")
            val thrown = ArrayList<String>()
            Recording().use { recording ->
                recording.enable("jdk.JavaExceptionThrow").withStackTrace()
                recording.start()
                repeat(200) { assertEquals(RuleFileProbe.Absent, source.probe("proj/.unidrive.ignore")) }
                recording.stop()
                recording.dump(dump)
            }
            RecordingFile.readAllEvents(dump).forEach { e ->
                val fromProbe = e.stackTrace?.frames?.any { it.method.type.name.endsWith("FileSystemIgnoreSource") } == true
                if (fromProbe) thrown += e.getClass("thrownClass").name
            }
            assertTrue(thrown.isEmpty(), "probing an absent file threw ${thrown.size} exceptions, e.g. ${thrown.firstOrNull()}")
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `compiled globs are cached across rule parses`() {
        val rules = "*.log\nbuild/\n/docs/**/*.tmp\n"
        val before = GlobPattern.compilations.get()
        IgnoreRules.parse(rules)
        val first = GlobPattern.compilations.get() - before
        IgnoreRules.parse(rules)
        IgnoreRules.parse(rules, base = "other")
        val again = GlobPattern.compilations.get() - before - first

        assertTrue(first in 1..3, "the first parse compiles its patterns: $first")
        assertEquals(0L, again, "the same patterns again are not compiled again")
    }
}
