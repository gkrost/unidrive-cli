package org.krost.unidrive.cli

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import kotlin.test.*

class BuildInfoTest {
    @Test
    fun `COMMIT is not blank`() {
        assertTrue(BuildInfo.COMMIT.isNotBlank(), "BuildInfo.COMMIT must not be blank")
    }

    // UD-733: BuildInfo also surfaces DIRTY + BUILD_INSTANT so the startup
    // banner can WARN on uncommitted builds and anchor every log to a build
    // instant. Tests pin the contract — generated file is overwritten on
    // every build, so a typo in the generator would break this until next
    // commit cycle.

    @Test
    fun `UD-733 - BUILD_INSTANT parses as a valid ISO-8601 instant`() {
        // Throws DateTimeParseException if generator emits a malformed string.
        Instant.parse(BuildInfo.BUILD_INSTANT)
    }

    @Test
    fun `UD-733 - versionString includes the dirty marker when DIRTY=true`() {
        // archive#574: the marker lives in the semver build metadata (`+<commit>.dirty`), not as a "-dirty"
        // suffix of the old "(commit-dirty)" shape.
        if (BuildInfo.DIRTY) {
            assertTrue(
                BuildInfo.versionString().contains("dirty"),
                "DIRTY=true builds must surface 'dirty' in versionString; was '${BuildInfo.versionString()}'",
            )
        } else {
            assertTrue(
                !BuildInfo.versionString().contains("dirty"),
                "DIRTY=false builds must NOT include 'dirty' in versionString; was '${BuildInfo.versionString()}'",
            )
        }
    }

    // spec §3.5 (unidrive-distribution-design): tagged-release builds print
    // the bare semver with NO commit suffix; non-tag (dev) builds carry the
    // commit id as semver build metadata ("+<commit>[.dirty]", archive#574). These
    // two invariants share
    // versionString()'s code path but are orthogonal — one named test each so
    // a future edit can't silently weaken one while the other still passes.
    //
    // The build mode is detected from BuildInfo itself: a bare semver
    // (versionString() == VERSION) is a tagged release; anything else is a
    // dev build. If either test is removed or loosened, the corresponding
    // §3.5 invariant silently regresses.

    private val isTaggedRelease: Boolean
        get() = BuildInfo.versionString() == BuildInfo.VERSION

    @Test
    fun `spec 3-5 - dev build versionString embeds COMMIT`() {
        if (isTaggedRelease) return // invariant N/A on tagged-release builds
        assertTrue(
            BuildInfo.versionString().contains(BuildInfo.COMMIT),
            "non-tag builds must embed the COMMIT short SHA; was '${BuildInfo.versionString()}'",
        )
    }

    @Test
    fun `spec 3-5 - tagged-release versionString is bare semver with no commit suffix`() {
        if (!isTaggedRelease) return // invariant N/A on dev builds
        assertEquals(
            BuildInfo.VERSION,
            BuildInfo.versionString(),
            "tagged-release builds must print the bare semver with no '(commit)' suffix",
        )
        assertFalse(
            BuildInfo.versionString().contains("("),
            "tagged-release versionString must not contain a commit/dirty suffix",
        )
    }

    // archive#574 (owner decision): Kubernetes style — `<major>.<minor>.<patch>+<commit>`; clients order on the
    // release part and use the commit id only to identify the build. A dirty build says so in the
    // metadata, never in the release part.

    @Test
    fun `spec 574 - dev build versionString is the release version plus commit build metadata`() {
        if (isTaggedRelease) return // invariant N/A on tagged-release builds
        val expected = if (BuildInfo.DIRTY) "${BuildInfo.VERSION}+${BuildInfo.COMMIT}.dirty" else "${BuildInfo.VERSION}+${BuildInfo.COMMIT}"
        assertEquals(
            expected,
            BuildInfo.versionString(),
            "a dev build's versionString must be '<VERSION>+<COMMIT>[.dirty]' (semver build metadata)",
        )
        // The release part is exactly VERSION, so a client ordering on it is ordering on the project version.
        assertTrue(
            BuildInfo.versionString().startsWith("${BuildInfo.VERSION}+"),
            "the release part of a dev build's versionString must be VERSION",
        )
    }
}

class BuildInfoReportTest {
    @Test
    fun `the version line names the channel and the commit before the build instant`() {
        assertEquals(
            "unidrive 0.0.2 (official, 3870d00d, built 2026-10-22T12:31:05Z)",
            BuildInfoReport.versionLine("0.0.2", "2026-10-22T12:31:05Z", "official", "3870d00d"),
        )
        assertEquals(
            "unidrive 0.0.2+3870d00d (unofficial build from source, built 2026-10-22T12:31:05Z)",
            BuildInfoReport.versionLine("0.0.2+3870d00d", "2026-10-22T12:31:05Z", "unofficial build from source", "3870d00d"),
        )
        // The first token pair stays what a reader of --version parsed before: "unidrive <semver[+metadata]>".
        assertTrue(Regex("""^unidrive [^ ]+ [(].+, built [^ ]+[)]$""").matches(BuildInfoReport.versionLine()))
    }

    @Test
    fun `the commit appears once, and dirty is spelled once`() {
        val dev = BuildInfoReport.versionLine("0.0.2+3870d00d.dirty", "", "unofficial build from source", "3870d00d")
        assertEquals("unidrive 0.0.2+3870d00d.dirty (unofficial build from source)", dev)
        assertEquals(1, Regex("3870d00d").findAll(dev).count())
        assertEquals("unidrive 0.0.2 (official, 3870d00d)", BuildInfoReport.versionLine("0.0.2", "", "official", "3870d00d"))
    }

    @Test
    fun `an unknown build instant leaves the channel and the commit in the line`() {
        assertEquals("unidrive 0.0.2 (official, 3870d00d)", BuildInfoReport.versionLine("0.0.2", "", "official", "3870d00d"))
        assertEquals("unidrive 0.0.2 (official, 3870d00d)", BuildInfoReport.versionLine("0.0.2", "unknown", "official", "3870d00d"))
    }

    @Test
    fun `a build that nobody marked is an unofficial build from source`() {
        assertEquals("unofficial build from source", BuildInfo.DEFAULT_CHANNEL)
        assertTrue(BuildInfo.CHANNEL.isNotBlank(), "BuildInfo.CHANNEL must not be blank")
        assertTrue(BuildInfoReport.versionLine().contains(BuildInfo.CHANNEL))
    }

    @Test
    fun `--version prints the version line, the product line and the IPC contract level, in that order`() {
        val lines = BuildInfoReport.versionLines().toList()
        assertEquals(3, lines.size, "the version line, the product line, the contract level: $lines")
        // Line 1 is what readers of --version matched before the level existed: unchanged, and still leading with "unidrive ".
        assertEquals(BuildInfoReport.versionLine(), lines[0])
        assertTrue(Regex("""^unidrive\s""").containsMatchIn(lines[0]), "line 1 leads with 'unidrive ': ${lines[0]}")
        assertEquals("${org.krost.unidrive.ProductNames.PRODUCT_NAME} engine", lines[1])
        assertEquals("IPC contract level ${DaemonRuntime.IPC_CONTRACT_LEVEL}", lines[2])
    }

    @Test
    fun `the contract level line is one integer a packager can parse without a daemon`() {
        val line = BuildInfoReport.versionLines().last()
        val level = Regex("""^IPC contract level (\d+)$""").matchEntire(line)?.groupValues?.get(1)?.toInt()
        assertEquals(DaemonRuntime.IPC_CONTRACT_LEVEL, level, "the last --version line is '$line'")
    }

    @Test
    fun `the report reads the contract level as an inlined constant and never loads the daemon`() {
        // A const val is inlined by the compiler: the class file of the report must not name DaemonRuntime, or --version
        // (which answers before logback, picocli's model or any extension) would load the daemon's class graph.
        val bytes =
            checkNotNull(BuildInfoReport::class.java.getResourceAsStream("BuildInfoReport.class")) { "BuildInfoReport.class" }
                .use { it.readBytes() }
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("DaemonRuntime"), "BuildInfoReport must not reference DaemonRuntime")
    }

    @Test
    fun `the build object of doctor json carries the contract level as an integer`() {
        val build = BuildInfoReport.json()
        assertEquals(DaemonRuntime.IPC_CONTRACT_LEVEL, build["contract_level"]?.jsonPrimitive?.int)
        assertFalse(build["contract_level"]!!.jsonPrimitive.isString, "an integer, not a string")
        // The members that were there stay.
        assertEquals(BuildInfo.versionString(), build["version"]?.jsonPrimitive?.content)
        assertEquals(BuildInfo.CHANNEL, build["channel"]?.jsonPrimitive?.content)
        assertEquals(BuildInfo.COMMIT, build["commit"]?.jsonPrimitive?.content)
    }

    @Test
    fun `the build time is epoch milliseconds UTC, null when the instant is unknown`() {
        assertEquals(1_792_672_265_000L, BuildInfoReport.buildTimeMs("2026-10-22T12:31:05Z"))
        assertEquals(null, BuildInfoReport.buildTimeMs(""))
        assertEquals(null, BuildInfoReport.buildTimeMs("not an instant"))
        assertEquals(Instant.parse(BuildInfo.BUILD_INSTANT).toEpochMilli(), BuildInfoReport.buildTimeMs(BuildInfo.BUILD_INSTANT))
    }
}
